package com.jiche.carwith.screen.sender

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarLifeHostProfileTest {
    @Test
    fun legacyProfileKeepsCarLife30() {
        assertEquals("3.0", CarLifeHostProfile.LEGACY.versionLabel)
        assertFalse(CarLifeHostProfile.LEGACY.defersChannels)
        assertFalse(CarLifeHostProfile.LEGACY.officialDeviceInfo)
    }

    @Test
    fun xiaomiProfileNegotiates41AndDefersChannels() {
        assertEquals("4.1", CarLifeHostProfile.XIAOMI_41.versionLabel)
        assertTrue(CarLifeHostProfile.XIAOMI_41.defersChannels)
        assertTrue(CarLifeHostProfile.XIAOMI_41.officialDeviceInfo)
    }
}
