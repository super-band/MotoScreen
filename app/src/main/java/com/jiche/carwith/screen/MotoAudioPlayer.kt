package com.jiche.carwith.screen

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper

/**
 * Plays CarLife's media (9240) and navigation (9241) PCM tracks on an explicitly
 * selected output. Android does not provide a public per-app API to force arbitrary
 * media to an A2DP device, but AudioTrack.setPreferredDevice is the supported
 * best-effort media-routing mechanism.
 */
class MotoAudioPlayer(
    private val context: Context,
    private val log: (String) -> Unit,
) {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val audioLock = Any()
    private var media: AudioTrack? = null
    private var tts: AudioTrack? = null
    private var mediaOut: AudioTrackOutput? = null
    private var ttsOut: AudioTrackOutput? = null
    private var mediaRate = 0
    private var mediaChannels = 0
    private var ttsRate = 0
    private var ttsChannels = 0
    private var lastRestore: Runnable? = null
    private var activeRouteId = -1
    @Volatile private var settings = AudioVolumeStore.current

    private val settingsListener: (AudioVolumeSettings) -> Unit = { value ->
        main.post {
            settings = value
            refreshRouteAndVolumes()
        }
    }
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            main.post(::refreshRouteAndVolumes)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            main.post(::refreshRouteAndVolumes)
        }
    }

    init {
        AudioVolumeStore.attach(context)
        settings = AudioVolumeStore.current
        AudioVolumeStore.listener = settingsListener
        audioManager.registerAudioDeviceCallback(deviceCallback, main)
        refreshRouteAndVolumes()
    }

    fun write(isTts: Boolean, pcm: ByteArray, sampleRate: Int, channels: Int) {
        if (pcm.isEmpty()) return
        synchronized(audioLock) {
            val device = resolveExplicitDevice()
            if (effectiveRoute() == AudioOutputRoute.BIKE_BLUETOOTH && device == null) {
                releaseTracksLocked()
                publishRouteUnavailable()
                return
            }
            applyRouteLocked(device)
            try {
                if (isTts) {
                    ensureTtsLocked(sampleRate, channels, device)
                    val out = ttsOut
                    if (out != null && !out.isClosed) {
                        out.send(pcm)
                        MiniState.setAudio(
                            "${routeLabel()} · 导航播报 · ${sampleRate / 1000} kHz",
                            Stage.OK,
                        )
                        duckMedia()
                    }
                } else {
                    ensureMediaLocked(sampleRate, channels, device)
                    val out = mediaOut
                    if (out != null && !out.isClosed) {
                        out.send(pcm)
                        MiniState.setAudio(
                            "${routeLabel()} · 媒体音频 · ${sampleRate / 1000} kHz",
                            Stage.OK,
                        )
                    }
                }
            } catch (error: Exception) {
                log("[AUDIO] PCM queue failed: ${error.javaClass.simpleName}: ${error.message}")
                MiniState.setAudio("音频输出异常，正在恢复", Stage.ERROR)
                if (isTts) closeTtsLocked() else closeMediaLocked()
            }
        }
    }

    private fun ensureMediaLocked(rate: Int, channels: Int, device: AudioDeviceInfo?) {
        if (mediaOut?.isClosed == false && mediaRate == rate && mediaChannels == channels) return
        closeMediaLocked()
        mediaRate = rate
        mediaChannels = channels
        val created = create(rate, channels, AudioAttributes.USAGE_MEDIA, AudioAttributes.CONTENT_TYPE_MUSIC, device)
        media = created?.first
        if (created != null) {
            mediaOut = AudioTrackOutput(
                AudioTrackSink(created.first),
                rate * channels * 2,
                created.second,
                log,
                "moto-audio-media",
            )
        }
        applyMediaVolume()
        log("[AUDIO] media ${rate}Hz ${channels}ch via ${routeLabel()}")
        if (mediaOut == null) MiniState.setAudio("${routeLabel()} · 媒体输出不可用", Stage.ERROR)
    }

    private fun ensureTtsLocked(rate: Int, channels: Int, device: AudioDeviceInfo?) {
        if (ttsOut?.isClosed == false && ttsRate == rate && ttsChannels == channels) return
        closeTtsLocked()
        ttsRate = rate
        ttsChannels = channels
        val created = create(
            rate,
            channels,
            AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
            AudioAttributes.CONTENT_TYPE_SPEECH,
            device,
        )
        tts = created?.first
        if (created != null) {
            ttsOut = AudioTrackOutput(
                AudioTrackSink(created.first),
                rate * channels * 2,
                created.second,
                log,
                "moto-audio-tts",
            )
        }
        applyNavigationVolume()
        log("[AUDIO] navigation ${rate}Hz ${channels}ch via ${routeLabel()}")
        if (ttsOut == null) MiniState.setAudio("${routeLabel()} · 导航输出不可用", Stage.ERROR)
    }

    private fun create(
        rate: Int,
        channels: Int,
        usage: Int,
        contentType: Int,
        device: AudioDeviceInfo?,
    ): Pair<AudioTrack, Int>? {
        val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) {
            log("[AUDIO] unsupported ${rate}Hz ${channels}ch")
            return null
        }
        val bytesPerSecond = rate * channels * 2
        val targetBuffer = maxOf(min * 3, bytesPerSecond / 2)
        return runCatching {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(usage)
                        .setContentType(contentType)
                        // CarWith captures media with REMOTE_SUBMIX; keep our own PCM
                        // out of that capture or the phone/Bluetooth output goes silent.
                        .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(mask)
                        .build(),
                )
                .setBufferSizeInBytes(targetBuffer)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                runCatching { track.setStartThresholdInFrames(1) }
            }
            if (device != null) {
                if (!track.setPreferredDevice(device)) {
                    if (effectiveRoute() == AudioOutputRoute.PHONE) {
                        // A bike A2DP link may exist only for AVRCP. If the phone
                        // speaker cannot be pinned, fall back to the system router
                        // instead of killing playback.
                        log("[AUDIO] phone speaker preference rejected; using system route")
                    } else {
                        track.release()
                        error("preferred route rejected: ${routeLabel()}")
                    }
                }
            }
            track to targetBuffer
        }.onFailure {
            log("[AUDIO] AudioTrack ${rate}Hz ${channels}ch failed: ${it.message}")
        }.getOrNull()
    }

    private fun refreshRouteAndVolumes() {
        synchronized(audioLock) {
            val device = resolveExplicitDevice()
            if (effectiveRoute() == AudioOutputRoute.BIKE_BLUETOOTH && device == null) {
                releaseTracksLocked()
                publishRouteUnavailable()
                return
            }
            applyRouteLocked(device)
            applyNavigationVolume()
            applyMediaVolume()
            if (mediaOut == null && ttsOut == null) {
                MiniState.setAudio("${routeLabel()} · 等待音频", Stage.WAIT)
            }
        }
    }

    private fun resolveExplicitDevice(): AudioDeviceInfo? {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        if (effectiveRoute() == AudioOutputRoute.BIKE_BLUETOOTH) {
            val selected = AudioSinkStore.load(context)
            return outputs
                .filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
                .sortedWith(
                    compareByDescending<AudioDeviceInfo> {
                        selected != null && it.address.equals(selected.address, ignoreCase = true)
                    }.thenByDescending { isBikeA2dp(it) },
                )
                .firstOrNull()
        }

        // Handlebar AVRCP needs an A2DP link. If that link is the CFMOTO bike,
        // keep this app's PCM on the phone speaker instead of the bike sink.
        if (outputs.none { isBikeA2dp(it) }) return null
        return outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
    }

    private fun isBikeA2dp(device: AudioDeviceInfo): Boolean {
        if (device.type != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) return false
        val name = device.productName?.toString().orEmpty()
        return name.contains("CFMOTO", ignoreCase = true) ||
            name.contains("CarBT", ignoreCase = true) ||
            name.contains("Car Multimedia", ignoreCase = true)
    }

    private fun applyRouteLocked(device: AudioDeviceInfo?) {
        val routeId = device?.id ?: DEFAULT_ROUTE_ID
        if (activeRouteId == routeId) return
        if (device == null) {
            // Android has no public clearPreferredDevice API. Recreate the tracks so
            // the system media router is free to choose speaker or a personal headset.
            releaseTracksLocked()
            activeRouteId = routeId
            return
        }
        activeRouteId = routeId
        mediaOut?.let { out ->
            if (!out.route(device)) {
                log("[AUDIO] media route rejected: ${routeLabel()}")
                releaseTracksLocked()
                publishRouteUnavailable()
                return
            }
        }
        ttsOut?.let { out ->
            if (!out.route(device)) {
                log("[AUDIO] navigation route rejected: ${routeLabel()}")
                releaseTracksLocked()
                publishRouteUnavailable()
            }
        }
    }

    private fun effectiveRoute(): AudioOutputRoute =
        if (MiniState.localCarLife) AudioOutputRoute.PHONE else settings.outputRoute
    private fun routeLabel(): String = when (effectiveRoute()) {
        AudioOutputRoute.PHONE -> "手机"
        AudioOutputRoute.BIKE_BLUETOOTH -> "车机蓝牙"
    }

    private fun publishRouteUnavailable() {
        MiniState.setAudio(
            when (effectiveRoute()) {
                AudioOutputRoute.PHONE -> "手机默认音频路由不可用"
                AudioOutputRoute.BIKE_BLUETOOTH -> "车机蓝牙未连接（需要 A2DP）"
            },
            Stage.ERROR,
        )
    }

    private fun duckMedia() {
        if (!settings.duckMediaDuringNavigation) {
            cancelDuckAndRestore()
            return
        }
        media?.setVolume(settings.mediaGain * DUCK_GAIN)
        lastRestore?.let(main::removeCallbacks)
        lastRestore = Runnable {
            synchronized(audioLock) {
                media?.setVolume(settings.mediaGain)
                lastRestore = null
            }
        }.also { main.postDelayed(it, 900) }
    }

    private fun applyVolumesLocked() {
        applyNavigationVolume()
        if (lastRestore != null && settings.duckMediaDuringNavigation) {
            media?.setVolume(settings.mediaGain * DUCK_GAIN)
        } else {
            cancelDuckAndRestoreLocked()
        }
    }

    private fun applyMediaVolume() {
        if (lastRestore != null && settings.duckMediaDuringNavigation) {
            media?.setVolume(settings.mediaGain * DUCK_GAIN)
        } else {
            media?.setVolume(settings.mediaGain)
        }
    }

    private fun applyNavigationVolume() {
        tts?.setVolume(settings.navigationGain)
    }

    private fun cancelDuckAndRestore() {
        synchronized(audioLock) { cancelDuckAndRestoreLocked() }
    }

    private fun cancelDuckAndRestoreLocked() {
        lastRestore?.let(main::removeCallbacks)
        lastRestore = null
        media?.setVolume(settings.mediaGain)
    }

    private fun closeMediaLocked() {
        mediaOut?.close()
        mediaOut = null
        media = null
        mediaRate = 0
        mediaChannels = 0
    }

    private fun closeTtsLocked() {
        ttsOut?.close()
        ttsOut = null
        tts = null
        ttsRate = 0
        ttsChannels = 0
    }

    /** Navigation end: drain the queued tail before releasing the TTS track. */
    fun endPrompt(isTts: Boolean) {
        if (!isTts) return
        synchronized(audioLock) {
            ttsOut?.finish()
            ttsOut = null
            tts = null
            ttsRate = 0
            ttsChannels = 0
        }
    }

    /** Explicit stop: cut both outputs immediately, without waiting for queued frames. */
    fun pause() {
        synchronized(audioLock) {
            closeMediaLocked()
            closeTtsLocked()
            activeRouteId = -1
        }
    }

    private fun releaseTracksLocked() {
        lastRestore?.let(main::removeCallbacks)
        lastRestore = null
        closeMediaLocked()
        closeTtsLocked()
        activeRouteId = -1
    }

    fun stop() {
        if (AudioVolumeStore.listener === settingsListener) {
            AudioVolumeStore.listener = null
        }
        runCatching { audioManager.unregisterAudioDeviceCallback(deviceCallback) }
        synchronized(audioLock) { releaseTracksLocked() }
        MiniState.setAudio("未连接", Stage.OFF)
    }

    companion object {
        private const val DUCK_GAIN = 0.32f
        private const val DEFAULT_ROUTE_ID = -2
    }
}
