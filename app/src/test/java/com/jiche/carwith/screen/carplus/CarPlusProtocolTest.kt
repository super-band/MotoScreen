package com.jiche.carwith.screen.carplus

import com.jiche.carwith.screen.sender.CarLifeHostProfile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class CarPlusProtocolTest {
    @Test
    fun legacyVersionIs30() {
        assertArrayEquals(
            byteArrayOf(0x08, 0x03, 0x10, 0x00),
            CarPlusProtocol.version(CarLifeHostProfile.LEGACY),
        )
    }

    @Test
    fun xiaomiVersionIs41() {
        assertArrayEquals(
            byteArrayOf(0x08, 0x04, 0x10, 0x01),
            CarPlusProtocol.version(CarLifeHostProfile.XIAOMI_41),
        )
    }

    @Test
    fun versionMatchResponseParsesFieldOne() {
        assertEquals(1L, CarPlusProtocol.readVarints(byteArrayOf(0x08, 0x01))[1])
    }

    @Test
    fun officialDeviceInfoUsesFifteenFieldsForCarWith() {
        val fields = CarPlusProtocol.readTextFields(
            CarPlusProtocol.headUnitInfo("1280x480", CarLifeHostProfile.XIAOMI_41),
        )
        assertEquals(15, fields.size)
        assertEquals("Android", fields[1])
    }

    @Test
    fun legacyDeviceInfoKeepsEightFields() {
        val fields = CarPlusProtocol.readTextFields(
            CarPlusProtocol.headUnitInfo("1280x480", CarLifeHostProfile.LEGACY),
        )
        assertEquals(8, fields.size)
        assertEquals("1280x480", fields[8])
    }

    @Test
    fun legacyVersionCallStillUses30() {
        assertArrayEquals(
            CarPlusProtocol.version(CarLifeHostProfile.LEGACY),
            CarPlusProtocol.version(),
        )
    }
}
