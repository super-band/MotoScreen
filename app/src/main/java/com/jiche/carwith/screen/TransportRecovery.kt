package com.jiche.carwith.screen

/**
 * Consecutive transport-failure budget adapted from CarWithin's TransportRecovery
 * (AGPL-3.0-only). Synchronized because PXC callbacks run on different threads.
 */
internal class TransportRecovery {
    private var failures = 0
    private var first: Long? = null
    private var last: Long? = null

    @Synchronized
    fun reset() {
        failures = 0
        beginTransport()
    }

    @Synchronized
    fun beginTransport() {
        first = null
        last = null
    }

    @Synchronized
    fun acknowledged(now: Long) {
        if (last?.let { now - it in 0L..GAP_MS } != true) first = now
        last = now
        if (now - (first ?: now) >= WINDOW_MS) failures = 0
    }

    @Synchronized
    fun nextDelay(sameRouteRetry: Boolean = false): Long? {
        if (sameRouteRetry) {
            if (failures != 0) return null
            failures++
            return 300L
        }
        if (failures >= MAX_FAILURES) return null
        return (BASE_DELAY_MS shl failures++).coerceAtMost(MAX_DELAY_MS)
    }

    companion object {
        const val MAX_FAILURES = 5
        const val WINDOW_MS = 15_000L
        const val GAP_MS = 4_000L
        const val BASE_DELAY_MS = 1_000L
        const val MAX_DELAY_MS = 8_000L
    }
}
