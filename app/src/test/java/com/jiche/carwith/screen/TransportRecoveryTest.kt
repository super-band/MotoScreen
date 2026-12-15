package com.jiche.carwith.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TransportRecoveryTest {
    @Test
    fun backoffSequenceAndExhaustion() {
        val recovery = TransportRecovery()
        assertEquals(1_000L, recovery.nextDelay())
        assertEquals(2_000L, recovery.nextDelay())
        assertEquals(4_000L, recovery.nextDelay())
        assertEquals(8_000L, recovery.nextDelay())
        assertEquals(8_000L, recovery.nextDelay())
        assertNull(recovery.nextDelay())
        assertNull(recovery.nextDelay())
    }

    @Test
    fun sustainedAcksResetBudget() {
        val recovery = TransportRecovery()
        assertEquals(1_000L, recovery.nextDelay())
        assertEquals(2_000L, recovery.nextDelay())
        recovery.beginTransport()
        for (i in 0..15) recovery.acknowledged(i * 1_000L)
        assertEquals(1_000L, recovery.nextDelay())
    }

    @Test
    fun gapLongerThanFourSecondsRestartsWindow() {
        val recovery = TransportRecovery()
        assertEquals(1_000L, recovery.nextDelay())
        recovery.beginTransport()
        recovery.acknowledged(0L)
        recovery.acknowledged(5_000L)
        // Two isolated acks are not a sustained 15s window.
        assertEquals(2_000L, recovery.nextDelay())
    }

    @Test
    fun resetClearsFailuresButBeginTransportDoesNot() {
        val recovery = TransportRecovery()
        recovery.nextDelay()
        recovery.beginTransport()
        assertEquals(2_000L, recovery.nextDelay())
        recovery.reset()
        assertEquals(1_000L, recovery.nextDelay())
    }

    @Test
    fun sameRouteRetryIsOnlyAllowedOnce() {
        val recovery = TransportRecovery()
        assertEquals(300L, recovery.nextDelay(sameRouteRetry = true))
        assertNull(recovery.nextDelay(sameRouteRetry = true))
    }
}
