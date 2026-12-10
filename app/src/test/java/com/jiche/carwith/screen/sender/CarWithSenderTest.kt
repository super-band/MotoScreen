package com.jiche.carwith.screen.sender

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CarWithSenderTest {
    @Test
    fun prefersCarlifeAdbActivityAndKeepsLegacyEntries() {
        assertEquals(
            "com.miui.carlink.castfwk.usb.CarlifeAdbActivity",
            CarWithSender.wirelessEntries.first(),
        )
        assertTrue(
            CarWithSender.wirelessEntries.any {
                it.contains("CarLifeWirelessConnectActivity")
            },
        )
    }

    @Test
    fun usesCarWith41Profile() {
        assertEquals(CarLifeHostProfile.XIAOMI_41, CarWithSender.hostProfile)
    }
}
