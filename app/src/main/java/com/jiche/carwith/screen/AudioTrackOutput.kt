package com.jiche.carwith.screen

import android.media.AudioDeviceInfo
import android.media.AudioTrack
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/** Minimal sink so the queue/worker can be tested on the JVM without AudioTrack. */
internal interface PcmSink {
    fun write(pcm: ByteArray, offset: Int, length: Int): Int
    fun play()
    fun stop()
    fun pause()
    fun release()
    fun setPreferredDevice(device: AudioDeviceInfo?): Boolean
    fun routedType(): Int? = null
}

internal class AudioTrackSink(private val track: AudioTrack) : PcmSink {
    override fun write(pcm: ByteArray, offset: Int, length: Int): Int =
        track.write(pcm, offset, length, AudioTrack.WRITE_BLOCKING)

    override fun play() { track.play() }
    override fun stop() { track.stop() }
    override fun pause() { track.pause() }
    override fun release() { track.release() }
    override fun setPreferredDevice(device: AudioDeviceInfo?): Boolean =
        track.setPreferredDevice(device)

    override fun routedType(): Int? = track.routedDevice?.type
}

/**
 * AudioTrack backpressure stays off the CarLife socket thread.
 * Adapted from CarWithin's PhoneAudioOutput (AGPL-3.0-only, CarLifeAudio.kt).
 */
internal class AudioTrackOutput(
    private val sink: PcmSink,
    bytesPerSecond: Int,
    private val bufferBytes: Int,
    private val log: (String) -> Unit,
    threadName: String,
) : AutoCloseable {
    private val queue = ArrayBlockingQueue<ByteArray>(32)
    private val prebufferTarget = min(
        max(1, (bytesPerSecond * 150L / 1000L).toInt()),
        max(1, bufferBytes / 2),
    )
    @Volatile private var closed = false
    @Volatile private var finishing = false

    val isClosed: Boolean get() = closed || finishing

    private val worker = Thread(::play, threadName).apply {
        isDaemon = true
        start()
    }

    /** Drain the queued tail, then stop and release the sink. */
    fun finish() {
        if (!isClosed) {
            finishing = true
            if (!queue.offer(ByteArray(0))) {
                queue.poll()
                queue.offer(ByteArray(0))
            }
        }
    }

    fun send(pcm: ByteArray) {
        if (closed || finishing || pcm.isEmpty()) return
        if (!queue.offer(pcm)) {
            queue.poll()
            queue.offer(pcm)
        }
    }

    fun route(device: AudioDeviceInfo?): Boolean {
        if (closed) return false
        return runCatching { sink.setPreferredDevice(device) }.getOrDefault(false)
    }

    private fun play() {
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
        try {
            var lastRoute = -1
            var playing = false
            var buffered = 0
            while (!closed) {
                if (finishing && queue.isEmpty()) {
                    if (!playing && buffered > 0) sink.play()
                    if (playing || buffered > 0) sink.stop()
                    return
                }
                val frame = when {
                    playing -> queue.poll(250, TimeUnit.MILLISECONDS)
                    buffered > 0 -> queue.poll(120, TimeUnit.MILLISECONDS)
                    else -> queue.take()
                }
                if (frame == null) {
                    if (playing) {
                        // The sender stopped without an explicit stop; leave ACTIVE underrun.
                        sink.stop()
                        playing = false
                        buffered = 0
                    } else if (buffered > 0) {
                        sink.play()
                        playing = true
                    }
                    continue
                }
                if (frame.isEmpty()) continue
                if (!playing && buffered + frame.size >= bufferBytes) {
                    sink.play()
                    playing = true
                }
                var written = 0
                while (!closed && written < frame.size) {
                    val count = sink.write(frame, written, frame.size - written)
                    if (count <= 0) {
                        if (!closed) log("[AUDIO] AudioTrack write failed: $count")
                        return
                    }
                    written += count
                }
                if (closed) return
                if (!playing) {
                    buffered += written
                    if (buffered >= prebufferTarget) {
                        sink.play()
                        playing = true
                    }
                }
                val route = runCatching { sink.routedType() }.getOrNull() ?: -1
                if (route != lastRoute) {
                    lastRoute = route
                    log("[AUDIO] route type=$route, wrote $written/${frame.size} bytes")
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (failure: IllegalStateException) {
            if (!closed) log("[AUDIO] output failed: ${failure.message}")
        } finally {
            closed = true
            runCatching { sink.release() }
        }
    }

    override fun close() {
        closed = true
        runCatching { sink.pause() }
        worker.interrupt()
    }
}
