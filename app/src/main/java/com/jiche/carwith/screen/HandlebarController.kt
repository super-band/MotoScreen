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

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.hardware.input.InputManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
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
        prefs(context).getLong(KEY_LONG_MS, 600L).coerceIn(300L, 1_500L)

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

    private val held = HashMap<String, HeldState>()
    private var pinnedVolume: Int? = null
    private var userVolume = -1
    private var focusRequest: AudioFocusRequest? = null
    private var silence: AudioTrack? = null
    private var silenceDeviceId = -1
    private val inputManager by lazy { context.getSystemService(InputManager::class.java) }
    private val inputListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = logInputDevices("added")
        override fun onInputDeviceRemoved(deviceId: Int) = logInputDevices("removed")
        override fun onInputDeviceChanged(deviceId: Int) = logInputDevices("changed")
    }
    private var reasserted = false
    private var lastEnterAt = 0L
    private var lastEnterDropLogAt = 0L
    @Volatile private var keyEventCount = 0
    @Volatile private var volumeEventCount = 0
    @Volatile private var keepAliveTicks = 0

    private data class HeldState(
        var downAt: Long,
        var longFired: Boolean,
        var repeat: Runnable? = null,
    )

    private val mediaAttrs by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
    }

    private val playbackActions = PlaybackState.ACTION_PLAY or
        PlaybackState.ACTION_PAUSE or
        PlaybackState.ACTION_PLAY_PAUSE or
        PlaybackState.ACTION_SKIP_TO_NEXT or
        PlaybackState.ACTION_SKIP_TO_PREVIOUS or
        PlaybackState.ACTION_FAST_FORWARD or
        PlaybackState.ACTION_REWIND

    private val playbackState = PlaybackState.Builder()
        .setActions(playbackActions)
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
            emit(HbGesture.NAV_BACK)
        }

        override fun onSkipToNext() {
            log("[BTN] AVRCP transport onSkipToNext")
            emit(HbGesture.NAV_FWD)
        }

        override fun onPlay() {
            log("[BTN] AVRCP transport onPlay")
            enterPress()
        }

        override fun onPause() {
            log("[BTN] AVRCP transport onPause")
            enterPress()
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
    }

    private val keepAlive = object : Runnable {
        override fun run() {
            if (!started) return
            activateSession()
            routeSilenceToBike()
            keepAliveTicks++
            // Heartbeat every ~30s: proves capture is armed even when no key arrives,
            // so "no AVRCP KEY lines" is distinguishable from "capture never started".
            if (keepAliveTicks % 8 == 0) {
                log(
                    "[BTN] heartbeat #$keepAliveTicks: sessionActive=${session?.isActive} " +
                        "keyEvents=$keyEventCount volumeEvents=$volumeEventCount " +
                        "bt=${bluetoothProfileSummary()} avrcp=${profileStateName(AVRCP_PROFILE)} " +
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
        log(
            "[BTN] ===== handlebar controller START (1.0.6 direct-map) " +
                "thread=${Thread.currentThread().name} =====",
        )
        log(
            "[BTN] config enabled=${HbMap.isEnabled(context)} doubleTap=${HbMap.doubleTapMs(context)}ms " +
                "longPress=${HbMap.longPressMs(context)}ms holds=${HbMap.holdsEnabled(context)}",
        )
        log("[BTN] map: fixed UP→up, DOWN→down, SET→select (legacy mapping ignored)")
        logBluetoothState()
        inputManager?.registerInputDeviceListener(inputListener, handler)
        logInputDevices("start")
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
            s.setPlaybackToLocal(mediaAttrs)
            s.isActive = true
            s.setPlaybackState(playbackState)
            session = s
            log("[BTN] MediaSession created (main thread); taking media focus")
            takeMediaFocus()
            pinVolume()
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
        log(
            "[BTN] bluetooth profiles: A2DP=${profileStateName(BluetoothProfile.A2DP)} " +
                "HFP=${profileStateName(BluetoothProfile.HEADSET)} " +
                "AVRCP=${profileStateName(AVRCP_PROFILE)}",
        )
        if (!isAnyAudioProfileConnected()) {
            log(
                "[BTN] WARNING: A2DP/HFP not connected — handlebar AVRCP will not reach the phone. " +
                    "Connect CFMOTO-18ccd1 (media/phone audio) in system Bluetooth first.",
            )
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun profileStateName(profile: Int): String = runCatching {
        val adapter = context.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
            ?: return "no-adapter"
        when (adapter.getProfileConnectionState(profile)) {
            BluetoothProfile.STATE_CONNECTED -> "CONNECTED"
            BluetoothProfile.STATE_CONNECTING -> "CONNECTING"
            BluetoothProfile.STATE_DISCONNECTING -> "DISCONNECTING"
            BluetoothProfile.STATE_DISCONNECTED -> "DISCONNECTED"
            else -> "UNKNOWN"
        }
    }.getOrElse { "ERR(${it.javaClass.simpleName})" }

    private fun isAnyAudioProfileConnected(): Boolean =
        profileStateName(BluetoothProfile.A2DP) == "CONNECTED" ||
            profileStateName(BluetoothProfile.HEADSET) == "CONNECTED"

    private fun bluetoothProfileSummary(): String =
        "A2DP=${profileStateName(BluetoothProfile.A2DP)}," +
            "HFP=${profileStateName(BluetoothProfile.HEADSET)}"

    private fun logInputDevices(reason: String) {
        val manager = inputManager ?: return
        val devices = ArrayList<android.view.InputDevice>()
        for (id in manager.getInputDeviceIds()) {
            runCatching { manager.getInputDevice(id) }.getOrNull()?.let { devices.add(it) }
        }
        if (devices.isEmpty()) {
            log("[BTN] input devices ($reason): none")
            return
        }
        for (device in devices) {
            log(
                "[BTN] input device ($reason) id=${device.id} name=${device.name} " +
                    "sources=0x${device.sources.toString(16)} keyboardType=${device.keyboardType} " +
                    "vendor=${device.vendorId} product=${device.productId}",
            )
        }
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
        reasserted = false
        handler.removeCallbacksAndMessages(null)
        inputManager?.unregisterInputDeviceListener(inputListener)
        held.values.forEach { state -> state.repeat?.let(handler::removeCallbacks) }
        held.clear()
        volumeObserver?.let { context.contentResolver.unregisterContentObserver(it) }
        volumeObserver = null
        releaseMediaFocus()
        unpinVolume()
        session?.isActive = false
        session?.release()
        session = null
        pinnedVolume = null
        lastEnterAt = 0L
        log(
            "[BTN] ===== handlebar controller STOP: saw $keyEventCount AVRCP key events, " +
                "$volumeEventCount volume events =====",
        )
    }

    /** Called by MotoLink when the bike has requested the first video frame. */
    fun onBikeLinkReady() {
        if (!started || reasserted) return
        reasserted = true
        log("[BTN] bike PXC link ready — scheduling media re-assert")
        handler.postDelayed({
            if (started) reassertMedia()
        }, REASSERT_SETTLE_MS)
    }

    private fun reassertMedia() {
        if (!started) return
        log("[BTN] re-asserting media focus so the dash re-reads our AVRCP player")
        releaseMediaFocus()
        session?.isActive = false
        handler.postDelayed({
            if (!started) return@postDelayed
            session?.isActive = true
            takeMediaFocus()
            pinVolume()
            log("[BTN] media focus re-asserted")
        }, REASSERT_GAP_MS)
    }

    private fun takeMediaFocus() {
        if (!started) return
        try {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(mediaAttrs)
                .setOnAudioFocusChangeListener(focusListener)
                .build()
            focusRequest = req
            val granted = audio?.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            log("[BTN] audio focus GAIN granted=$granted")
        } catch (error: Exception) {
            log("[BTN] audio focus failed: ${error.javaClass.simpleName}: ${error.message}")
        }
        startSilence()
        routeSilenceToBike()
        publishMetadata()
        cancelMediaNotification()
        session?.isActive = true
        session?.setPlaybackState(playbackState)
    }

    /**
     * A2DP may connect after the silent track was created. Route the silent
     * stream to the bike so its AVRCP player sees an active media stream.
     * The real CarLife PCM is still pinned to the phone speaker separately.
     */
    private fun routeSilenceToBike() {
        val track = silence ?: return
        val outputs = audio?.getDevices(AudioManager.GET_DEVICES_OUTPUTS) ?: return
        val bike = outputs.firstOrNull {
            it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP &&
                (it.productName?.toString().orEmpty().contains("CFMOTO", true) ||
                    it.productName?.toString().orEmpty().contains("CarBT", true) ||
                    it.productName?.toString().orEmpty().contains("Car Multimedia", true))
        } ?: return
        if (silenceDeviceId == bike.id) return
        if (track.setPreferredDevice(bike)) {
            silenceDeviceId = bike.id
            log("[BTN] silent track routed to bike A2DP (${bike.productName})")
        } else {
            log("[BTN] silent track A2DP route rejected (${bike.productName})")
        }
    }

    private fun releaseMediaFocus() {
        cancelMediaNotification()
        stopSilence()
        try {
            focusRequest?.let { audio?.abandonAudioFocusRequest(it) }
        } catch (error: Exception) {
            log("[BTN] abandon focus failed: ${error.javaClass.simpleName}")
        }
        focusRequest = null
        log("[BTN] media focus released")
    }

    /** A looping silent track makes Android treat this session as actually playing. */
    private fun startSilence() {
        if (silence != null) return
        try {
            val rate = 8_000
            val frames = rate
            val zeros = ShortArray(frames)
            val track = AudioTrack.Builder()
                .setAudioAttributes(mediaAttrs)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(frames * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track.write(zeros, 0, zeros.size)
            track.setLoopPoints(0, frames, -1)
            track.setVolume(0f)
            track.play()
            silence = track
            log("[BTN] silent media track started")
        } catch (error: Exception) {
            log("[BTN] silent track failed: ${error.javaClass.simpleName}: ${error.message}")
        }
    }

    private fun stopSilence() {
        try {
            silence?.pause()
            silence?.flush()
            silence?.release()
        } catch (_: Exception) {
        }
        silence = null
        silenceDeviceId = -1
    }

    private fun publishMetadata() {
        session?.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, "投屏")
                // AVRCP head units print "Unavailable" when artist/album are absent.
                // Non-breaking spaces keep the attributes present but visually blank.
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "\u00A0")
                .putString(MediaMetadata.METADATA_KEY_ALBUM, "\u00A0")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, 3_600_000L)
                .build(),
        )
    }

    private fun postMediaNotification() {
        val active = session ?: return
        try {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    MEDIA_CHANNEL,
                    "${Brand.CHINESE_NAME} 车把控制",
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
            val notification = Notification.Builder(context, MEDIA_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("${Brand.CHINESE_NAME} · 车把控制")
                .setContentText("车把按键已接管，音乐可能暂停")
                .setStyle(Notification.MediaStyle().setMediaSession(active.sessionToken))
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .build()
            manager.notify(MEDIA_NOTIFICATION_ID, notification)
            log("[BTN] media notification posted")
        } catch (error: Exception) {
            log("[BTN] media notification failed: ${error.javaClass.simpleName}: ${error.message}")
        }
    }

    private fun cancelMediaNotification() {
        try {
            context.getSystemService(NotificationManager::class.java)
                .cancel(MEDIA_NOTIFICATION_ID)
        } catch (_: Exception) {
        }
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
            scheduleLongPress(channel, state)
        } else if (!state.longFired && HbMap.holdsEnabled(context)) {
            // Some pods express a long press through key repeat instead of down/up timing.
            state.repeat?.let(handler::removeCallbacks)
            state.repeat = null
            state.longFired = true
            state.downAt = 0L
            log("[BTN] LONG-PRESS (repeat) channel=$channel key=${keyName(keyCode)} repeat=$repeatCount")
            emit(longGestureOf(channel))
        }
    }

    private fun scheduleLongPress(channel: String, state: HeldState) {
        state.repeat?.let(handler::removeCallbacks)
        state.repeat = null
        if (!HbMap.holdsEnabled(context) || channel == "sel") return
        val runnable = object : Runnable {
            override fun run() {
                val current = held[channel] ?: return
                if (current.downAt == 0L || !started) return
                if (!current.longFired) {
                    current.longFired = true
                    log(
                        "[BTN] LONG-PRESS channel=$channel " +
                            "after=${HbMap.longPressMs(context)}ms — start repeat",
                    )
                    emit(longGestureOf(channel))
                } else {
                    emit(longGestureOf(channel))
                }
                handler.postDelayed(this, REPEAT_MS)
            }
        }
        state.repeat = runnable
        handler.postDelayed(runnable, HbMap.longPressMs(context))
    }

    private fun onKeyUp(keyCode: Int) {
        val channel = channelOf(keyCode) ?: return
        val state = held[channel] ?: return
        state.repeat?.let(handler::removeCallbacks)
        state.repeat = null
        if (state.longFired) {
            state.longFired = false
            state.downAt = 0L
            log("[BTN] KEY-UP channel=$channel after long/repeat — no extra click")
            return
        }
        val heldMs = SystemClock.elapsedRealtime() - state.downAt
        state.downAt = 0L
        val longMs = HbMap.longPressMs(context)
        log("[BTN] KEY-UP channel=$channel held=${heldMs}ms longThreshold=${longMs}ms holdsOn=${HbMap.holdsEnabled(context)}")
        if (HbMap.holdsEnabled(context) && heldMs >= longMs) {
            emit(longGestureOf(channel))
        } else {
            val (single, _) = tapGesturesOf(channel)
            log("[BTN] KEY-UP channel=$channel → immediate ${single.id}")
            emit(single)
        }
    }

    private fun onVolumeChanged() {
        val now = safeVolume() ?: return
        val pinned = pinnedVolume ?: return
        if (now == pinned) return
        volumeEventCount++
        val jump = now - pinned
        val magnitude = kotlin.math.abs(jump)
        val maxVolume = runCatching {
            audio?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 25
        }.getOrDefault(25)
        val up = jump > 0
        val single = if (up) HbGesture.NAV_BACK else HbGesture.NAV_FWD

        // Put the stream back before doing UI work; otherwise the next press is measured
        // from a moving baseline or has no headroom at volume 0/max.
        repinVolume()
        if (magnitude > maxGestureSteps(maxVolume)) {
            log(
                "[BTN] AVRCP VOLUME ignored: ${if (up) "+" else "-"}$magnitude " +
                    "($pinned→$now, max=$maxVolume) — too large for a handlebar press",
            )
            return
        }
        log(
            "[BTN] AVRCP VOLUME: ${if (up) "+" else ""}$jump (pinned=$pinned now=$now) " +
                "→ ${if (up) "UP" else "DOWN"} max=$maxVolume",
        )
        emit(single)
    }

    private fun enterPress() {
        val now = SystemClock.elapsedRealtime()
        val gap = now - lastEnterAt
        if (gap in 0 until ENTER_MIN_GAP_MS) {
            if (now - lastEnterDropLogAt > 2_000L) {
                lastEnterDropLogAt = now
                log("[BTN] play/pause ${gap}ms after last one — feedback loop dropped")
            }
            return
        }
        lastEnterAt = now
        emit(HbGesture.SELECT)
    }

    private fun emit(gesture: HbGesture) {
        val action = directActionOf(gesture)
        log(
            "[BTN] CLICK button=${buttonLabel(gesture)} gesture=${gesture.id} " +
                "→ action=${action.id}",
        )
        onAction(action)
    }

    /** Fixed physical mapping: up -> D-pad up, down -> D-pad down, SET -> select. */
    private fun directActionOf(gesture: HbGesture): HbAction = when (gesture) {
        HbGesture.NAV_BACK,
        HbGesture.NAV_BACK_2,
        HbGesture.NAV_BACK_LONG,
        -> HbAction.DPAD_UP

        HbGesture.NAV_FWD,
        HbGesture.NAV_FWD_2,
        HbGesture.NAV_FWD_LONG,
        -> HbAction.DPAD_DOWN

        HbGesture.SELECT,
        HbGesture.SELECT_2,
        -> HbAction.SELECT

        HbGesture.SELECT_LONG -> HbAction.BACK
    }

    private fun buttonLabel(gesture: HbGesture): String = when (gesture) {
        HbGesture.NAV_BACK,
        HbGesture.NAV_BACK_2,
        HbGesture.NAV_BACK_LONG,
        -> "UP"

        HbGesture.NAV_FWD,
        HbGesture.NAV_FWD_2,
        HbGesture.NAV_FWD_LONG,
        -> "DOWN"

        HbGesture.SELECT,
        HbGesture.SELECT_2,
        HbGesture.SELECT_LONG,
        -> "SET"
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

    private fun pinVolume() {
        val am = audio ?: return
        val max = runCatching { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }
            .getOrDefault(25)
        if (userVolume < 0) userVolume = safeVolume() ?: (max / 2)
        val target = (max / 2).coerceIn(1, (max - 1).coerceAtLeast(1))
        pinnedVolume = target
        runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0) }
        log("[BTN] volume pinned at $target/$max (user=$userVolume)")
    }

    private fun repinVolume() {
        val am = audio ?: return
        val pin = pinnedVolume ?: return
        runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, pin, 0) }
    }

    private fun unpinVolume() {
        val am = audio ?: return
        val restore = userVolume
        pinnedVolume = null
        userVolume = -1
        if (restore >= 0) {
            runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, restore, 0) }
            log("[BTN] volume restored to $restore")
        }
    }

    private companion object {
        /** BluetoothProfile.AVRCP; not public in the SDK but stable in AOSP. */
        const val AVRCP_PROFILE = 6
        const val KEEP_ALIVE_MS = 4_000L
        const val REPEAT_MS = 140L
        const val ENTER_MIN_GAP_MS = 150L
        const val REASSERT_SETTLE_MS = 1_500L
        const val REASSERT_GAP_MS = 500L
        const val MEDIA_CHANNEL = "moto_handlebar_media"
        const val MEDIA_NOTIFICATION_ID = 7

        fun maxGestureSteps(maxVolume: Int): Int =
            kotlin.math.max(4, kotlin.math.ceil(maxVolume * 0.28).toInt())
    }
}
