package com.jiche.carwith.screen

import android.media.AudioDeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AudioTrackOutputTest {
    private class FakeSink(private val gate: CountDownLatch? = null) : PcmSink {
        val writes = Collections.synchronizedList(ArrayList<Byte>())
        @Volatile var writesStarted = 0
        @Volatile var playCount = 0
        @Volatile var stopCount = 0
        @Volatile var pauseCount = 0
        @Volatile var releaseCount = 0

        override fun write(pcm: ByteArray, offset: Int, length: Int): Int {
            writesStarted++
            gate?.await(2, TimeUnit.SECONDS)
            synchronized(writes) {
                for (i in offset until offset + length) writes.add(pcm[i])
            }
            return length
        }

        override fun play() { playCount++ }
        override fun stop() { stopCount++ }
        override fun pause() { pauseCount++ }
        override fun release() { releaseCount++ }
        override fun setPreferredDevice(device: AudioDeviceInfo?): Boolean = true
    }

    private fun awaitUntil(timeoutMs: Long = 2_000L, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue("condition not met in ${timeoutMs}ms", condition())
    }

    @Test
    fun singlePacketPlaysAndWritesAllBytes() {
        val sink = FakeSink()
        val out = AudioTrackOutput(sink, 48_000 * 2 * 2, 8_192, {}, "test-audio")
        out.send(ByteArray(100) { 7 })
        awaitUntil { sink.writes.size == 100 }
        awaitUntil { sink.playCount >= 1 }
        assertFalse(out.isClosed)
        out.close()
        awaitUntil { sink.releaseCount == 1 }
    }

    @Test
    fun finishesDrainsTailThenReleases() {
        val sink = FakeSink()
        val out = AudioTrackOutput(sink, 48_000 * 2 * 2, 8_192, {}, "test-audio")
        out.send(ByteArray(20) { 1 })
        out.send(ByteArray(30) { 2 })
        out.finish()
        awaitUntil { sink.releaseCount == 1 }
        assertEquals(50, sink.writes.size)
        assertTrue(out.isClosed)
    }

    @Test
    fun queueDropsOldestWhenFull() {
        val gate = CountDownLatch(1)
        val sink = FakeSink(gate)
        val out = AudioTrackOutput(sink, 8_000, 4_000, {}, "test-audio")
        out.send(byteArrayOf(0))
        awaitUntil { sink.writesStarted >= 1 }
        for (i in 1..40) out.send(byteArrayOf(i.toByte()))
        gate.countDown()
        awaitUntil { sink.writes.size >= 33 }
        assertTrue(sink.writes.contains(40.toByte()))
        assertFalse(sink.writes.contains(1.toByte()))
        out.close()
    }

    @Test
    fun idlePlaybackStopsTrack() {
        val sink = FakeSink()
        val out = AudioTrackOutput(sink, 48_000, 4_096, {}, "test-audio")
        out.send(ByteArray(16) { 3 })
        awaitUntil { sink.writes.size == 16 }
        awaitUntil { sink.stopCount >= 1 }
        out.close()
    }

    @Test
    fun closeStopsFurtherWrites() {
        val sink = FakeSink()
        val out = AudioTrackOutput(sink, 16_000, 4_096, {}, "test-audio")
        out.close()
        out.send(ByteArray(10) { 4 })
        awaitUntil { sink.releaseCount == 1 }
        assertTrue(sink.writes.isEmpty())
        assertTrue(out.isClosed)
    }
}
