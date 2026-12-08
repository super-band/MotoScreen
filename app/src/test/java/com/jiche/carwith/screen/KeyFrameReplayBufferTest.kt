package com.jiche.carwith.screen

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyFrameReplayBufferTest {
    private class Clock(var now: Long) {
        val buffer: KeyFrameReplayBuffer = KeyFrameReplayBuffer { now }
    }

    @Test
    fun replayRequiresCachedFrameAndActiveWindow() {
        val clock = Clock(1_000L)
        assertNull(clock.buffer.replay(minGapMs = 600L, maxAgeMs = 10_000L))

        clock.buffer.cache(byteArrayOf(1, 2, 3), 800, 386)
        assertNull(clock.buffer.replay(minGapMs = 600L, maxAgeMs = 10_000L))

        clock.buffer.arm(8_000L)
        val frame = clock.buffer.replay(minGapMs = 600L, maxAgeMs = 10_000L)
        assertArrayEquals(byteArrayOf(1, 2, 3), frame)
        assertEquals(1L, clock.buffer.count)
        assertTrue(clock.buffer.active())
    }

    @Test
    fun replayIsThrottledAndStopsAfterWindow() {
        val clock = Clock(0L)
        clock.buffer.cache(byteArrayOf(9), 1280, 480)
        clock.buffer.arm(2_000L)

        assertNotNullReplay(clock)
        assertNull(clock.buffer.replay(600L, 10_000L)) // same instant, throttled

        clock.now = 600L
        assertNotNullReplay(clock)

        clock.now = 2_001L
        assertFalse(clock.buffer.active())
        assertNull(clock.buffer.replay(600L, 10_000L))
        assertEquals(2L, clock.buffer.count)
    }

    @Test
    fun staleKeyFrameIsNotReplayed() {
        val clock = Clock(0L)
        clock.buffer.cache(byteArrayOf(7), 800, 480)
        clock.buffer.arm(20_000L)
        clock.now = 10_001L
        assertNull(clock.buffer.replay(600L, 10_000L))
        assertEquals(0L, clock.buffer.count)
    }

    @Test
    fun repeatedArmExtendsWindowButClearRemovesCachedFrame() {
        val clock = Clock(100L)
        clock.buffer.cache(byteArrayOf(4, 5), 800, 386)
        clock.buffer.arm(1_000L)
        clock.buffer.arm(8_000L)
        clock.now = 2_000L
        assertNotNullReplay(clock)

        clock.buffer.clear()
        assertFalse(clock.buffer.active())
        assertNull(clock.buffer.replay(600L, 10_000L))
        assertEquals(1L, clock.buffer.count)
    }

    private fun assertNotNullReplay(clock: Clock) {
        org.junit.Assert.assertNotNull(clock.buffer.replay(600L, 10_000L))
    }
}
