package com.jiche.carwith.screen

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.SystemClock
import android.view.Surface
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs

/** Car+ H.264 decode -> adaptive bike canvas encode pipeline. */
class MiniVideoPipeline(
    private val log: (String) -> Unit,
    sourceWidth: Int = 1280,
    sourceHeight: Int = 480,
) {
    @Volatile private var sourceWidth = sourceWidth
    @Volatile private var sourceHeight = sourceHeight
    private val compositor = AaCompositor(log)
    private val frames = LinkedBlockingDeque<ByteArray>(8)
    private val directFrames = LinkedBlockingDeque<ByteArray>(8)
    @Volatile private var codec: MediaCodec? = null
    @Volatile private var inputSurface: Surface? = null
    @Volatile private var running = false
    @Volatile private var awaitKeyframe = false
    @Volatile private var codecConfig: ByteArray? = null
    private var drain: Thread? = null
    @Volatile private var targetWidth = 0
    @Volatile private var targetHeight = 0
    @Volatile private var lastFit = ScreenFit.STRETCH
    @Volatile private var lastInsets = CanvasInsets()
    @Volatile private var lastFps = 30
    @Volatile private var lastForceTranscode = false
    @Volatile private var lastForceDirect = false
    @Volatile private var directActive = false
    @Volatile private var directAwaitKeyframe = true
    @Volatile private var directParamSets: ByteArray? = null

    // Latest complete IDR (with SPS/PPS when available) for gap replay. The bike pulls one
    // frame at a time; a rotation or sender restart can leave several seconds with no new
    // IDR, which the dashboard treats as a dead stream and tears down the session.
    private val keyFrameReplay = KeyFrameReplayBuffer { SystemClock.elapsedRealtime() }

    val decoderInputSurface: Surface? get() = compositor.inputSurface
    val streamWidth: Int get() = sourceWidth
    val streamHeight: Int get() = sourceHeight
    val isDirectActive: Boolean get() = directActive
    val directReplayCount: Long get() = keyFrameReplay.count
    val directReplayActive: Boolean get() = keyFrameReplay.active()

    companion object {
        private const val KEY_FRAME_MAX_AGE_MS = 10_000L
        private const val REPLAY_MIN_GAP_MS = 600L
        const val STREAM_START_REPLAY_MS = 8_000L
        const val PREVIEW_SWITCH_REPLAY_MS = 20_000L
    }

    fun start() {
        if (running) return
        running = true
        compositor.start(sourceWidth, sourceHeight)
        log("[MINI] source ${sourceWidth}x$sourceHeight, output waits for bike canvas")
    }

    fun updateSourceSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (sourceWidth == width && sourceHeight == height) return
        sourceWidth = width
        sourceHeight = height
        compositor.updateCaptureSize(width, height)
        // Full-content car test build: keep the sender's own orientation and let STRETCH fill
        // the landscape canvas. All geometry is logged by AaCompositor [DIAG] lines.
        compositor.setSourceCropRegion(0f, 0f, 1f, 1f)
        compositor.setSourceRotation(0)
        MiniState.setSourceSize(width, height)
        log("[MINI] source size updated to ${width}x$height rot=0 crop=full fit=STRETCH")
        if (directActive) {
            MiniState.setOutputSize(width, height, "直通")
        }
        if (directActive && targetWidth > 0 && !lastForceDirect &&
            (lastForceTranscode ||
                !directEligible(width, height, targetWidth, targetHeight, lastFit, lastInsets))
        ) {
            log("[MINI] direct no longer eligible; switching to transcode")
            directActive = false
            configureBikeCanvas(
                targetWidth,
                targetHeight,
                lastFit,
                lastInsets,
                lastFps,
                lastForceTranscode,
            )
        }
    }

    fun setSourceCropRegion(x0: Float, y0: Float, x1: Float, y1: Float) {
        compositor.setSourceCropRegion(x0, y0, x1, y1)
    }

    /** Map a phone-preview touch point to source-pixel coordinates (crop aware). */
    fun mapPreviewToSource(x: Float, y: Float, viewW: Int, viewH: Int): Pair<Int, Int>? =
        compositor.mapPreviewToSource(x, y, viewW, viewH)

    @Synchronized
    fun configureBikeCanvas(
        width: Int = 800,
        height: Int = 386,
        fit: ScreenFit = ScreenFit.STRETCH,
        insets: CanvasInsets = CanvasInsets(),
        fps: Int = 30,
        forceTranscode: Boolean = false,
        forceDirect: Boolean = false,
    ) {
        targetWidth = width
        targetHeight = height
        lastFit = fit
        lastInsets = insets
        lastFps = fps
        lastForceTranscode = forceTranscode
        if (codec != null) return
        // A later PXC callback may pass defaults; keep an explicitly forced direct path.
        if (directActive && lastForceDirect && !forceTranscode) return
        lastForceDirect = forceDirect
        if (directActive &&
            !forceTranscode &&
            directEligible(sourceWidth, sourceHeight, width, height, fit, insets)
        ) {
            return
        }
        if (forceDirect ||
            (!forceTranscode &&
                directEligible(sourceWidth, sourceHeight, width, height, fit, insets))
        ) {
            directActive = true
            directAwaitKeyframe = true
            directFrames.clear()
            inputSurface = null
            val actualW = sourceWidth.takeIf { it > 0 } ?: width
            val actualH = sourceHeight.takeIf { it > 0 } ?: height
            log(
                "[MINI] DIRECT forced=${forceDirect} actual=${actualW}x$actualH " +
                    "canvas=${width}x$height (no re-encode)",
            )
            MiniState.updateEncoderCodec("直通 · 原码转发")
            MiniState.updateVideoMode("直通")
            MiniState.setOutputSize(actualW, actualH, "直通")
            return
        }
        log(
            "[MINI] direct skipped source=${sourceWidth}x$sourceHeight " +
                "canvas=${width}x$height fit=$fit insets=${insets.summary()} " +
                "forceTranscode=$forceTranscode",
        )
        directActive = false
        directFrames.clear()
        // H.264 4:2:0 requires even dimensions; the bike reports its native canvas at runtime.
        val encodeWidth = width.coerceAtLeast(2) and -2
        val encodeHeight = height.coerceAtLeast(2).let { if (it and 1 == 0) it else it + 1 }
        val safeFps = fps.coerceIn(1, 60)
        val policy = VideoCodecPolicy.forEncoder(encodeWidth, encodeHeight, safeFps)
        val candidates = encoderCandidates(encodeWidth, encodeHeight, safeFps)
        log(
            "[MINI] encoder candidates=" +
                candidates.joinToString {
                    "${it.name ?: "default"}:${it.hardware}:secure=${it.secure}"
                },
        )
        var c: MediaCodec? = null
        var selected: EncoderChoice? = null
        var surface: Surface? = null
        var lastFailure: Throwable? = null
        var explicitProfileLevel = true
        var profileLevelFallback = false
        for (useProfileLevel in booleanArrayOf(true, false)) {
            for (candidate in candidates) {
                try {
                    val configured = createEncoder(
                        candidate,
                        encodeWidth,
                        encodeHeight,
                        safeFps,
                        policy,
                        useProfileLevel,
                    )
                    c = configured.first
                    surface = configured.second
                    selected = candidate
                    explicitProfileLevel = useProfileLevel
                    profileLevelFallback = !useProfileLevel
                    break
                } catch (error: Exception) {
                    lastFailure = error
                    log(
                        "[MINI] encoder rejected ${candidate.name ?: "default"} " +
                            "hardware=${candidate.hardware} " +
                            "profileLevel=$useProfileLevel: ${error.message}",
                    )
                }
            }
            if (c != null) break
            if (useProfileLevel) {
                log("[MINI] all encoders rejected explicit profile/level; retrying codec defaults")
            }
        }
        val activeCodec = c
        val activeSurface = surface
        if (activeCodec == null || activeSurface == null) {
            throw (lastFailure ?: IllegalStateException("No surface H.264 encoder available"))
        }
        inputSurface = activeSurface
        c = activeCodec
        codec = c
        compositor.setOutput(
            activeSurface,
            encodeWidth,
            encodeHeight,
            sourceWidth,
            sourceHeight,
            fit,
            insets,
        )
        drain = thread(name = "carplus-encode", isDaemon = true) { drainLoop(c) }
        log(
            "[MINI] encoder started ${activeCodec.name} " +
                "hardware=${selected?.hardware == true} ${encodeWidth}x$encodeHeight@$safeFps " +
                "bitrate=${policy.bitrate} level=${policy.avcLevel} fit=$fit " +
                "insets=${insets.summary()} " +
                "explicitProfileLevel=$explicitProfileLevel " +
                "profileLevelFallback=$profileLevelFallback",
        )
        MiniState.updateEncoderCodec(
            "${activeCodec.name} · " +
                CodecCandidatePolicy.displayKind(selected?.hardware == true),
        )
        MiniState.updateVideoMode("转码")
        MiniState.setOutputSize(
            encodeWidth,
            encodeHeight,
            when (fit) {
                ScreenFit.FIT -> "完整显示"
                ScreenFit.FILL -> "铺满裁切"
                ScreenFit.STRETCH -> "拉伸铺满"
            },
        )
    }

    fun updateCanvasLayout(fit: ScreenFit, insets: CanvasInsets) {
        compositor.updateCanvasLayout(fit, insets)
    }

    fun attachPreview(surface: Surface, width: Int, height: Int) {
        compositor.setPreview(surface, width, height)
    }

    fun updatePreviewSize(width: Int, height: Int) {
        compositor.updatePreviewSize(width, height)
    }

    fun clearPreview() = compositor.clearPreview()

    fun attachBikePreview(surface: Surface, width: Int, height: Int) {
        compositor.setBikePreview(surface, width, height)
    }

    fun updateBikePreviewSize(width: Int, height: Int) {
        compositor.updateBikePreviewSize(width, height)
    }

    fun clearBikePreview() = compositor.clearBikePreview()

    /**
     * Feed CarLife's raw H.264 for the optional direct path. This is called for
     * every received frame, even while transcoding, so SPS/PPS are already cached
     * if the bike later negotiates a direct connection.
     */
    fun feedStream(data: ByteArray, length: Int) {
        if (length <= 0) return
        val normalized = H264Nal.normalize(data, length)
        H264Nal.paramSets(normalized, normalized.size)?.let { directParamSets = it }
        val key = H264Nal.hasIdr(normalized, normalized.size)
        var accessUnit = normalized
        if (key) {
            val sets = directParamSets
            if (sets != null && !H264Nal.hasSps(accessUnit, accessUnit.size)) {
                accessUnit = ByteArray(sets.size + accessUnit.size).also {
                    sets.copyInto(it)
                    accessUnit.copyInto(it, sets.size)
                }
            }
            keyFrameReplay.cache(accessUnit, sourceWidth, sourceHeight)
        }
        if (!directActive) return
        if (directAwaitKeyframe && !key) return
        if (key) directAwaitKeyframe = false

        if (!directFrames.offerLast(accessUnit)) {
            directFrames.pollFirst()
            directFrames.offerLast(accessUnit)
        }
    }

    /** Open a bounded window in which a cached IDR can fill a pull with no fresh frame. */
    fun armReplay(durationMs: Long, reason: String = "gap") {
        keyFrameReplay.arm(durationMs)
        log("[MINI] keyframe replay armed ${durationMs}ms ($reason)")
    }

    fun stopReplay() {
        keyFrameReplay.stop()
    }

    /** Return a throttled cached IDR only inside an active replay window on the direct path. */
    fun replayFrame(minGapMs: Long = REPLAY_MIN_GAP_MS): ByteArray? {
        if (!directActive) return null
        return keyFrameReplay.replay(minGapMs, KEY_FRAME_MAX_AGE_MS)?.also {
            val snap = keyFrameReplay.snapshot()
            log("[MINI] keyframe replay ${it.size}B from ${snap.width}x${snap.height}")
        }
    }

    fun onBikeDataStart() {
        frames.clear()
        directFrames.clear()
        awaitKeyframe = true
        directAwaitKeyframe = true
        armReplay(STREAM_START_REPLAY_MS, "bike data start")
        requestKeyframe("bike attached")
    }

    fun onPreviewSwitch() {
        armReplay(PREVIEW_SWITCH_REPLAY_MS, "preview switch")
    }

    /** Direct produced no bike pull; switch to the normal encoder path immediately. */
    @Synchronized
    fun fallbackToTranscode(reason: String): Boolean {
        if (!directActive) return false
        log("[MINI] DIRECT fallback: $reason")
        directActive = false
        lastForceDirect = false
        lastForceTranscode = true
        directFrames.clear()
        if (targetWidth <= 0 || targetHeight <= 0) return false
        configureBikeCanvas(
            targetWidth,
            targetHeight,
            lastFit,
            lastInsets,
            lastFps,
            forceTranscode = true,
            forceDirect = false,
        )
        if (codec != null) requestKeyframe("direct fallback")
        return codec != null
    }

    fun pollFrame(timeoutMs: Long): ByteArray? =
        try {
            if (directActive) {
                directFrames.pollFirst(timeoutMs, TimeUnit.MILLISECONDS)
            } else {
                frames.pollFirst(timeoutMs, TimeUnit.MILLISECONDS)
            }
        } catch (_: InterruptedException) {
            null
        }

    fun requestKeyframe(reason: String) {
        if (directActive) {
            log("[MINI] direct waiting for sender IDR ($reason)")
            return
        }
        try {
            codec?.setParameters(android.os.Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
            log("[MINI] IDR requested ($reason)")
        } catch (_: Exception) {
        }
    }

    private fun directEligible(
        sourceW: Int,
        sourceH: Int,
        targetW: Int,
        targetH: Int,
        fit: ScreenFit,
        insets: CanvasInsets,
    ): Boolean =
        sourceW > 0 && sourceH > 0 && targetW > 0 && targetH > 0 &&
            abs(sourceW - targetW) <= 8 && abs(sourceH - targetH) <= 8 &&
            fit == ScreenFit.STRETCH && insets.isEmpty

    private data class EncoderChoice(
        val name: String?,
        val hardware: Boolean,
        val secure: Boolean,
    )

    private fun encoderCandidates(width: Int, height: Int, fps: Int): List<EncoderChoice> {
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        val infos = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            .filter { it.isEncoder && it.supportedTypes.any { type -> type.equals(mime, true) } }
            .distinctBy { it.name }
        val surfaceCapable = infos.filter { supportsEncoderSurface(it, mime) }
        val sizeCapable = surfaceCapable.filter { supportsEncoderSizeRate(it, mime, width, height, fps) }
        return sizeCapable.ifEmpty { surfaceCapable }.ifEmpty { infos }
            .sortedWith(
                compareBy<MediaCodecInfo>(
                    { CodecCandidatePolicy.rank(it.name, it.isHardwareAccelerated) },
                    { it.name },
                ),
            )
            .map {
                EncoderChoice(
                    name = it.name,
                    hardware = it.isHardwareAccelerated,
                    secure = CodecCandidatePolicy.isSecure(it.name),
                )
            }
            .ifEmpty { listOf(EncoderChoice(null, false, false)) }
    }

    private fun supportsEncoderSurface(info: MediaCodecInfo, mime: String): Boolean =
        runCatching {
            info.getCapabilitiesForType(mime).colorFormats.contains(
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
            )
        }.getOrDefault(false)

    private fun supportsEncoderSizeRate(
        info: MediaCodecInfo,
        mime: String,
        width: Int,
        height: Int,
        fps: Int,
    ): Boolean = runCatching {
        val capabilities = info.getCapabilitiesForType(mime)
        val video = capabilities.videoCapabilities ?: return@runCatching true
        video.areSizeAndRateSupported(width, height, fps.toDouble()) ||
            video.isSizeSupported(width, height)
    }.getOrDefault(true)

    private fun createEncoder(
        choice: EncoderChoice,
        width: Int,
        height: Int,
        fps: Int,
        policy: VideoEncoderPolicy,
        useProfileLevel: Boolean,
    ): Pair<MediaCodec, Surface> {
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        val codec = choice.name?.let(MediaCodec::createByCodecName)
            ?: MediaCodec.createEncoderByType(mime)
        try {
            val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                )
                setInteger(MediaFormat.KEY_BIT_RATE, policy.bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (useProfileLevel) {
                    setInteger(
                        MediaFormat.KEY_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
                    )
                    setInteger(MediaFormat.KEY_LEVEL, policy.avcLevel)
                }
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 900_000L)
                setInteger(MediaFormat.KEY_LATENCY, 1)
                // No B-frames: the bike pulls frames one-way and cannot reorder.
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                // Keep SPS/PPS attached to sync frames so a late joiner or an IDR
                // request after a drop recovers without a separate config buffer.
                runCatching {
                    setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                }
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            codec.start()
            return codec to surface
        } catch (error: Exception) {
            runCatching { codec.release() }
            throw error
        }
    }

    private fun drainLoop(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val index = try {
                c.dequeueOutputBuffer(info, 100_000)
            } catch (error: Exception) {
                if (running) log("[MINI] encoder stopped: ${error.message}")
                break
            }
            if (index < 0) continue
            try {
                if (info.size > 0) {
                    val buffer = c.getOutputBuffer(index)
                    if (buffer != null) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        val bytes = ByteArray(info.size)
                        buffer.get(bytes)
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            codecConfig = normalizeAnnexB(bytes)
                        } else {
                            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                            if (!awaitKeyframe || key) {
                                if (key) awaitKeyframe = false
                                val config = codecConfig
                                val accessUnit = normalizeAnnexB(
                                    if (key && config != null) config + bytes else bytes,
                                )
                                if (!frames.offerLast(accessUnit)) {
                                    frames.pollFirst()
                                    frames.offerLast(accessUnit)
                                }
                            }
                        }
                    }
                }
            } finally {
                try {
                    c.releaseOutputBuffer(index, false)
                } catch (_: Exception) {
                }
            }
        }
    }

    fun stop() {
        running = false
        frames.clear()
        directFrames.clear()
        keyFrameReplay.clear()
        try {
            compositor.release()
        } catch (_: Exception) {
        }
        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        try {
            codec?.release()
        } catch (_: Exception) {
        }
        codec = null
        inputSurface = null
        MiniState.updateVideoMode("未启动")
        MiniState.updateEncoderCodec("未启动")
    }

    /**
     * Normalize an encoded access unit to Annex-B start codes (00 00 00 01).
     * Some encoders emit length-prefixed (AVCC) NAL units — the bike's decoder
     * expects Annex-B, so convert when needed and pass data through untouched
     * when it is already Annex-B or unparseable.
     */
    private fun normalizeAnnexB(data: ByteArray): ByteArray {
        if (hasAnnexBStartCode(data)) return data
        var offset = 0
        val output = java.io.ByteArrayOutputStream(data.size + 16)
        while (offset < data.size) {
            if (offset + 4 > data.size) return data
            val length =
                ((data[offset].toInt() and 0xff) shl 24) or
                    ((data[offset + 1].toInt() and 0xff) shl 16) or
                    ((data[offset + 2].toInt() and 0xff) shl 8) or
                    (data[offset + 3].toInt() and 0xff)
            offset += 4
            if (length <= 0 || offset + length > data.size) return data
            output.write(byteArrayOf(0, 0, 0, 1))
            output.write(data, offset, length)
            offset += length
        }
        return output.toByteArray()
    }

    private fun hasAnnexBStartCode(data: ByteArray): Boolean {
        var index = 0
        while (index + 3 < data.size) {
            if (data[index] == 0.toByte() &&
                data[index + 1] == 0.toByte() &&
                (data[index + 2] == 1.toByte() ||
                    (data[index + 2] == 0.toByte() && data[index + 3] == 1.toByte()))
            ) {
                return true
            }
            index++
        }
        return false
    }
}
