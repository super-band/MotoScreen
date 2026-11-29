// SPDX-License-Identifier: AGPL-3.0-or-later
// Handlebar button capture adapted from the OpenCfMoto / ionutradu252 fork
// (Copyright (C) 2026 Alexandru and the OpenCfMoto contributors, AGPL-3.0-or-later).
//
// Physical handlebar buttons reach the phone over Bluetooth AVRCP — NOT over the
// PXC/Wi-Fi mirroring link — so the phone must be paired to the bike over Bluetooth.
// To make the dash emit its AVRCP transport keys we register a MediaSession that
// looks like a real, playing media player. Two families of input are handled:
//   * discrete transport keys (NEXT/PREV/PLAY_PAUSE) arrive as KeyEvents with
//     ACTION_DOWN/UP and key-repeat, so they support single / double / long press;
//   * volume ▲/▼ on non-touch dashes are AVRCP *absolute volume* writes, not key
//     events — we watch STREAM_MUSIC via a ContentObserver and read the direction
//     from the jump (a big jump means the dash coalesced a double press).
// A gesture is resolved to a semantic ButtonAction via a per-bike preference map,
// then handed to onAction; the caller decides how to send it to the CarLife engine.
package com.jiche.carwith.screen

import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.content.IntentCompat

/** Semantic gestures a CFMOTO handlebar can produce, independent of the physical pod. */
internal enum class HbGesture(val id: String, val default: HbAction) {
    NAV_BACK("navBack", HbAction.KNOB_BACK),
    NAV_BACK_2("navBack2", HbAction.DPAD_LEFT),
    NAV_BACK_LONG("navBackLong", HbAction.NONE),
    NAV_FWD("navFwd", HbAction.KNOB_FORWARD),
    NAV_FWD_2("navFwd2", HbAction.DPAD_RIGHT),
    NAV_FWD_LONG("navFwdLong", HbAction.NONE),
    SELECT("select", HbAction.SELECT),
    SELECT_2("select2", HbAction.BACK),
    SELECT_LONG("selectLong", HbAction.HOME),
    ;

    companion object {
        fun byId(id: String?): HbGesture? = entries.firstOrNull { it.id == id }
    }
}

/** Semantic action a gesture is mapped to. The caller decides the wire command. */
internal enum class HbAction(val id: String) {
    NONE("none"),
    KNOB_BACK("knobBack"),
    KNOB_FORWARD("knobFwd"),
    SELECT("select"),
    BACK("back"),
    HOME("home"),
    ASSISTANT("assistant"),
    DPAD_UP("up"),
    DPAD_DOWN("down"),
    DPAD_LEFT("left"),
    DPAD_RIGHT("right"),
    PLAY("play"),
    PAUSE("pause"),
    ;

    companion object {
        fun byId(id: String?): HbAction? = entries.firstOrNull { it.id == id }
    }
}

/** Gesture → action mapping, persisted per install so it can be made configurable later. */
internal object HbMap {
    private const val PREF = "moto_handlebar_map"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_DOUBLE_MS = "double_ms"
    private const val KEY_LONG_MS = "long_ms"
    private const val KEY_HOLDS = "holds"

    fun get(context: Context, gesture: HbGesture): HbAction =
        HbAction.byId(prefs(context).getString(gesture.id, null)) ?: gesture.default

    fun set(context: Context, gesture: HbGesture, action: HbAction) {
        prefs(context).edit().putString(gesture.id, action.id).apply()
    }

    fun reset(context: Context) {
        val p = prefs(context)
        val e = p.edit()
        HbGesture.entries.forEach { e.remove(it.id) }
        e.apply()
    }

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun doubleTapMs(context: Context): Long =
        prefs(context).getLong(KEY_DOUBLE_MS, 350L).coerceIn(180L, 900L)

    fun longPressMs(context: Context): Long =
        prefs(context).getLong(KEY_LONG_MS, 550L).coerceIn(300L, 1_500L)

    fun holdsEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_HOLDS, true)

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
}

/**
 * Captures handlebar button input and emits semantic [HbAction]s.
 *
 * Call [start] when a CarLife session is up (so the physical keys have somewhere
 * to go) and [stop] when it tears down. All callbacks run on the main looper.
 */
internal class HandlebarController(
    private val context: Context,
    private val log: (String) -> Unit,
    private val onAction: (HbAction) -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val audio: AudioManager? = context.getSystemService(AudioManager::class.java)
    private var session: MediaSession? = null
    private var volumeObserver: ContentObserver? = null
    private var started = false

    private val pendingTaps = HashMap<HbGesture, Runnable>()
    private val held = HashMap<String, HeldState>()
    private var pinnedVolume: Int? = null
    @Volatile private var keyEventCount = 0
    @Volatile private var volumeEventCount = 0
    @Volatile private var keepAliveTicks = 0

    private data class HeldState(var downAt: Long, var longFired: Boolean)

    private val playbackState = PlaybackState.Builder()
        .setState(PlaybackState.STATE_PLAYING, 0L, 1f)
        .build()

    private val callback = object : MediaSession.Callback() {
        override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
            val key = IntentCompat.getParcelableExtra(mediaButtonIntent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                ?: return false
            keyEventCount++
            val channel = channelOf(key.keyCode)
            val actionName = when (key.action) {
                KeyEvent.ACTION_DOWN -> "DOWN"
                KeyEvent.ACTION_UP -> "UP"
                else -> "OTHER(${key.action})"
            }
            // Log every incoming key the first time / on DOWN; throttle key-repeat spam.
            if (channel == null) {
                // Unmapped: dump everything so a new pod keycode can be identified from the log.
                log(
                    "[BTN] AVRCP KEY (unmapped): code=${key.keyCode} (${keyName(key.keyCode)}) " +
                        "action=$actionName repeat=${key.repeatCount} scan=${key.scanCode} " +
                        "meta=${key.metaState} device=${key.deviceId} source=${key.source} " +
                        "flags=${key.flags} time=${key.eventTime}",
                )
            } else if (key.repeatCount <= 1 && (key.action == KeyEvent.ACTION_UP || key.action == KeyEvent.ACTION_DOWN)) {
                log(
                    "[BTN] AVRCP KEY: code=${key.keyCode} (${keyName(key.keyCode)}) action=$actionName " +
                        "repeat=${key.repeatCount} channel=$channel scan=${key.scanCode} device=${key.deviceId}",
                )
            }
            when (key.action) {
                KeyEvent.ACTION_DOWN -> onKeyDown(key.keyCode, key.repeatCount)
                KeyEvent.ACTION_UP -> onKeyUp(key.keyCode)
            }
            return true
        }

        override fun onSkipToPrevious() {
            log("[BTN] AVRCP transport onSkipToPrevious")
            detectTap(HbGesture.NAV_BACK, HbGesture.NAV_BACK_2)
        }

        override fun onSkipToNext() {
            log("[BTN] AVRCP transport onSkipToNext")
            detectTap(HbGesture.NAV_FWD, HbGesture.NAV_FWD_2)
        }

        override fun onPlay() {
            log("[BTN] AVRCP transport onPlay")
            detectTap(HbGesture.SELECT, HbGesture.SELECT_2)
        }

        override fun onPause() {
            log("[BTN] AVRCP transport onPause")
            detectTap(HbGesture.SELECT, HbGesture.SELECT_2)
        }
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        val name = when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> "GAIN"
            AudioManager.AUDIOFOCUS_LOSS -> "LOSS"
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> "LOSS_TRANSIENT"
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> "LOSS_DUCK"
            else -> "CHANGE_$change"
        }
        log("[BTN] audio focus → $name")
        if (change == AudioManager.AUDIOFOCUS_GAIN) pinnedVolume = safeVolume()
    }

    private val keepAlive = object : Runnable {
        override fun run() {
            if (!started) return
            activateSession()
            keepAliveTicks++
            // Heartbeat every ~30s: proves capture is armed even when no key arrives,
            // so "no AVRCP KEY lines" is distinguishable from "capture never started".
            if (keepAliveTicks % 8 == 0) {
                log(
                    "[BTN] heartbeat #$keepAliveTicks: sessionActive=${session?.isActive} " +
                        "keyEvents=$keyEventCount volumeEvents=$volumeEventCount " +
                        "(${if (keyEventCount + volumeEventCount == 0) "still waiting for AVRCP input — check Bluetooth pairing" else "receiving input"})",
                )
            }
            handler.postDelayed(this, KEEP_ALIVE_MS)
        }
    }

    fun start() {
        if (started) return
        started = true
        keyEventCount = 0
        volumeEventCount = 0
        keepAliveTicks = 0
        // Banner FIRST so a startup crash still leaves its trace in the log.
        val enabledGestures = HbGesture.entries.joinToString { "${it.id}=${HbMap.get(context, it).id}" }
        log(
            "[BTN] ===== handlebar controller START (v0.10.12) thread=${Thread.currentThread().name} =====",
        )
        log(
            "[BTN] config enabled=${HbMap.isEnabled(context)} doubleTap=${HbMap.doubleTapMs(context)}ms " +
                "longPress=${HbMap.longPressMs(context)}ms holds=${HbMap.holdsEnabled(context)}",
        )
        log("[BTN] map: $enabledGestures")
        logBluetoothState()
        log(
            "[BTN] REQUIREMENT: phone must be Bluetooth-paired to bike (AVRCP). " +
                "Buttons travel over Bluetooth, NOT the PXC/WiFi video link. " +
                "Watch for [BTN] AVRCP KEY / VOLUME lines below when pressing handlebar buttons.",
        )
        // MediaSession MUST be built on a Looper thread. onReady runs on the decoder
        // output thread (no Looper) — building it there throws
        // "Handler.<init> ... Looper.mQueue on a null object reference" and the whole
        // startup used to vanish silently. Post to main instead.
        handler.post { initOnMainThread() }
    }

    private fun initOnMainThread() {
        if (!started) return
        try {
            val s = MediaSession(context, "${Brand.CHINESE_NAME} Handlebar")
            s.setFlags(
                MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS,
            )
            s.setCallback(callback)
            s.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, Brand.CHINESE_NAME)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, "Handlebar")
                    .build(),
            )
            s.isActive = true
            s.setPlaybackState(playbackState)
            session = s
            log("[BTN] MediaSession active (main thread) — ready for AVRCP keys")

            requestFocus()
            pinnedVolume = safeVolume()
            val observer = object : ContentObserver(handler) {
                override fun onChange(selfChange: Boolean) = onVolumeChanged()
            }
            volumeObserver = observer
            context.contentResolver.registerContentObserver(
                Settings.System.CONTENT_URI,
                true,
                observer,
            )
            handler.postDelayed(keepAlive, KEEP_ALIVE_MS)
            log("[BTN] volume observer registered — capture fully armed")
        } catch (error: Throwable) {
            log("[BTN] INIT FAILED: ${error.javaClass.simpleName}: ${error.message}")
            log(
                "[BTN] stack: " + error.stackTrace.take(4).joinToString(" | ") {
                    "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}"
                },
            )
        }
    }

    // Lint cannot see that hasBluetoothConnectPermission() gates the adapter calls below.
    @android.annotation.SuppressLint("MissingPermission")
    private fun logBluetoothState() {
        val line = runCatching {
            val adapter = context.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
            when {
                adapter == null -> "[BTN] bluetooth: NO ADAPTER"
                !hasBluetoothConnectPermission() ->
                    "[BTN] bluetooth: BLUETOOTH_CONNECT not granted — enable it in App settings (AVRCP keys need it)"
                !adapter.isEnabled -> "[BTN] bluetooth: OFF — enable Bluetooth + pair to bike (AVRCP needs it)"
                else -> {
                    val bonded = try {
                        adapter.bondedDevices
                    } catch (_: SecurityException) {
                        emptySet()
                    }
                    val names = bonded.joinToString { it.name ?: "?" }.ifEmpty { "none" }
                    "[BTN] bluetooth: ON bonded=${bonded.size} [$names]"
                }
            }
        }.getOrElse { "[BTN] bluetooth: state unavailable (${it.message})" }
        log(line)
    }

    @Suppress("DEPRECATION")
    private fun hasBluetoothConnectPermission(): Boolean =
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    fun stop() {
        if (!started) return
        started = false
        handler.removeCallbacksAndMessages(null)
        pendingTaps.clear()
        held.clear()
        volumeObserver?.let { context.contentResolver.unregisterContentObserver(it) }
        volumeObserver = null
        abandonFocus()
        session?.isActive = false
        session?.release()
        session = null
        pinnedVolume = null
        log(
            "[BTN] ===== handlebar controller STOP: saw $keyEventCount AVRCP key events, " +
                "$volumeEventCount volume events =====",
        )
    }

    private fun activateSession() {
        session?.let {
            it.isActive = true
            it.setPlaybackState(playbackState)
        }
    }

    private fun onKeyDown(keyCode: Int, repeatCount: Int) {
        val channel = channelOf(keyCode) ?: return
        val state = held.getOrPut(channel) { HeldState(0L, false) }
        if (repeatCount == 0) {
            state.downAt = SystemClock.elapsedRealtime()
            state.longFired = false
        } else if (!state.longFired && HbMap.holdsEnabled(context)) {
            // Key repeat is how many pods express a long press.
            state.longFired = true
            state.downAt = 0L
            log("[BTN] LONG-PRESS (repeat) channel=$channel key=${keyName(keyCode)} repeat=$repeatCount")
            emit(longGestureOf(channel))
        }
    }

    private fun onKeyUp(keyCode: Int) {
        val channel = channelOf(keyCode) ?: return
        val state = held[channel] ?: return
        if (state.longFired) {
            state.longFired = false
            return
        }
        val heldMs = SystemClock.elapsedRealtime() - state.downAt
        state.downAt = 0L
        val longMs = HbMap.longPressMs(context)
        log("[BTN] KEY-UP channel=$channel held=${heldMs}ms longThreshold=${longMs}ms holdsOn=${HbMap.holdsEnabled(context)}")
        if (HbMap.holdsEnabled(context) && heldMs >= longMs) {
            emit(longGestureOf(channel))
        } else {
            val (single, double) = tapGesturesOf(channel)
            detectTap(single, double)
        }
    }

    private fun onVolumeChanged() {
        val now = safeVolume() ?: return
        val pinned = pinnedVolume
        pinnedVolume = now
        if (pinned == null || now == pinned) return
        volumeEventCount++
        val jump = now - pinned
        val up = jump > 0
        val single = if (up) HbGesture.NAV_BACK else HbGesture.NAV_FWD
        val double = if (up) HbGesture.NAV_BACK_2 else HbGesture.NAV_FWD_2
        // A single big jump means the dash merged a double press into one write.
        val magnitude = kotlin.math.abs(jump)
        val forceDouble = magnitude >= DOUBLE_TAP_STEPS
        log(
            "[BTN] AVRCP VOLUME: ${if (up) "+" else ""}$jump (pinned=$pinned now=$now) " +
                "→ ${if (up) "back" else "forward"} forceDouble=$forceDouble (threshold=$DOUBLE_TAP_STEPS)",
        )
        detectTap(single, double, forceDouble)
    }

    private fun detectTap(single: HbGesture, double: HbGesture, forceDouble: Boolean = false) {
        val pending = pendingTaps[single]
        if (forceDouble || pending != null) {
            if (pending != null) {
                handler.removeCallbacks(pending)
                pendingTaps.remove(single)
            }
            log("[BTN] DOUBLE-TAP gesture=${double.id} (windowHit=${pending != null} forced=$forceDouble)")
            emit(double)
            return
        }
        val runnable = Runnable {
            pendingTaps.remove(single)
            log("[BTN] SINGLE-TAP gesture=${single.id} (window elapsed, no second press)")
            emit(single)
        }
        pendingTaps[single] = runnable
        log("[BTN] tap window opened for ${single.id} (${HbMap.doubleTapMs(context)}ms)")
        handler.postDelayed(runnable, HbMap.doubleTapMs(context))
    }

    private fun emit(gesture: HbGesture) {
        val action = HbMap.get(context, gesture)
        log("[BTN] EMIT gesture=${gesture.id} → action=${action.id}")
        onAction(action)
    }

    private fun channelOf(keyCode: Int): String? = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_PREVIOUS,
        KeyEvent.KEYCODE_MEDIA_REWIND,
        -> "back"

        KeyEvent.KEYCODE_MEDIA_NEXT,
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
        -> "fwd"

        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_MEDIA_PLAY,
        KeyEvent.KEYCODE_MEDIA_PAUSE,
        KeyEvent.KEYCODE_MEDIA_STOP,
        KeyEvent.KEYCODE_HEADSETHOOK,
        -> "sel"

        // Some pods send plain volume keys instead of absolute volume writes.
        KeyEvent.KEYCODE_VOLUME_UP -> "back"
        KeyEvent.KEYCODE_VOLUME_DOWN -> "fwd"

        else -> null
    }

    private fun keyName(code: Int): String = when (code) {
        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> "MEDIA_PREVIOUS"
        KeyEvent.KEYCODE_MEDIA_REWIND -> "MEDIA_REWIND"
        KeyEvent.KEYCODE_MEDIA_NEXT -> "MEDIA_NEXT"
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> "MEDIA_FAST_FORWARD"
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> "MEDIA_PLAY_PAUSE"
        KeyEvent.KEYCODE_MEDIA_PLAY -> "MEDIA_PLAY"
        KeyEvent.KEYCODE_MEDIA_PAUSE -> "MEDIA_PAUSE"
        KeyEvent.KEYCODE_MEDIA_STOP -> "MEDIA_STOP"
        KeyEvent.KEYCODE_HEADSETHOOK -> "HEADSETHOOK"
        KeyEvent.KEYCODE_VOLUME_UP -> "VOLUME_UP"
        KeyEvent.KEYCODE_VOLUME_DOWN -> "VOLUME_DOWN"
        else -> "KEY_$code"
    }

    private fun tapGesturesOf(channel: String): Pair<HbGesture, HbGesture> = when (channel) {
        "back" -> HbGesture.NAV_BACK to HbGesture.NAV_BACK_2
        "fwd" -> HbGesture.NAV_FWD to HbGesture.NAV_FWD_2
        else -> HbGesture.SELECT to HbGesture.SELECT_2
    }

    private fun longGestureOf(channel: String): HbGesture = when (channel) {
        "back" -> HbGesture.NAV_BACK_LONG
        "fwd" -> HbGesture.NAV_FWD_LONG
        else -> HbGesture.SELECT_LONG
    }

    private fun safeVolume(): Int? = runCatching {
        audio?.getStreamVolume(AudioManager.STREAM_MUSIC)
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun requestFocus() {
        val am = audio ?: return
        val result = am.requestAudioFocus(
            focusListener,
            AudioManager.STREAM_MUSIC,
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
        )
        log("[BTN] audio focus request result=$result")
    }

    @Suppress("DEPRECATION")
    private fun abandonFocus() {
        audio?.abandonAudioFocus(focusListener)
    }

    private companion object {
        const val DOUBLE_TAP_STEPS = 3
        const val KEEP_ALIVE_MS = 4_000L
    }
}
