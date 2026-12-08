package com.jiche.carwith.screen

/**
 * Holds the most recent complete IDR so the dashboard can be fed a known-good frame when
 * the sender stops producing new pictures for a short while (screen rotation, CarLife
 * restart). Pure clock injection keeps the replay policy testable on the JVM.
 */
internal class KeyFrameReplayBuffer(
    private val now: () -> Long,
) {
    @Volatile private var keyFrame: ByteArray? = null
    @Volatile private var keyWidth = 0
    @Volatile private var keyHeight = 0
    @Volatile private var keyAt = 0L
    @Volatile private var replayUntil = 0L
    private var lastReplayAt: Long? = null
    @Volatile private var replayedFrames = 0L

    val count: Long get() = replayedFrames

    fun active(): Boolean = replayUntil > now()

    /** Cache a frame that already contains SPS/PPS when the sender supplied them. */
    @Synchronized
    fun cache(frame: ByteArray, width: Int, height: Int) {
        keyFrame = frame.copyOf()
        keyWidth = width
        keyHeight = height
        keyAt = now()
    }

    @Synchronized
    fun arm(durationMs: Long) {
        val until = now() + durationMs.coerceAtLeast(0L)
        if (until > replayUntil) replayUntil = until
    }

    @Synchronized
    fun stop() {
        replayUntil = 0L
    }

    @Synchronized
    fun clear() {
        keyFrame = null
        keyWidth = 0
        keyHeight = 0
        keyAt = 0L
        replayUntil = 0L
        lastReplayAt = null
    }

    /**
     * Returns a throttled copy of the cached IDR. Returns null outside the replay window,
     * before any frame was cached, when the cached frame is too old, or when called again
     * before the minimum gap.
     */
    @Synchronized
    fun replay(
        minGapMs: Long,
        maxAgeMs: Long,
    ): ByteArray? {
        val frame = keyFrame ?: return null
        val current = now()
        if (replayUntil <= current || current - keyAt > maxAgeMs) return null
        val previous = lastReplayAt
        if (previous != null && current - previous < minGapMs) return null
        lastReplayAt = current
        replayedFrames++
        return frame.copyOf()
    }

    @Synchronized
    fun snapshot(): Snapshot = Snapshot(keyFrame?.size ?: 0, keyWidth, keyHeight, keyAt, replayUntil)

    data class Snapshot(
        val keyBytes: Int,
        val width: Int,
        val height: Int,
        val cachedAt: Long,
        val replayUntil: Long,
    )
}
