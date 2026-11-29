package com.jiche.carwith.screen

import com.jiche.carwith.screen.carplus.CarPlusProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HandlebarTest {
    @Test
    fun hardKeyPayloadIsField1Varint() {
        // CarlifeCarHardKeyCode{ keycode = 0x10 } → 0x08 0x10
        val payload = CarPlusProtocol.carHardKeyCode(CarPlusProtocol.HardKey.SEEK_ADD)
        assertEquals(2, payload.size)
        assertEquals(0x08.toByte(), payload[0])
        assertEquals(0x10.toByte(), payload[1])
    }

    @Test
    fun hardKeyCommandUsesTouchServiceType() {
        val wire = CarPlusProtocol.command(
            CarPlusProtocol.TOUCH_CAR_HARD_KEY_CODE,
            CarPlusProtocol.carHardKeyCode(CarPlusProtocol.HardKey.SEEK_SUB),
        )
        // 8-byte header + 2-byte payload; service type is big-endian in bytes 4..7.
        assertEquals(10, wire.size)
        assertEquals(2, (wire[0].toInt() and 0xff shl 8) or (wire[1].toInt() and 0xff))
        val decodedType = ((wire[4].toInt() and 0xff) shl 24) or
            ((wire[5].toInt() and 0xff) shl 16) or
            ((wire[6].toInt() and 0xff) shl 8) or
            (wire[7].toInt() and 0xff)
        assertEquals(CarPlusProtocol.TOUCH_CAR_HARD_KEY_CODE, decodedType)
        assertEquals(0x0f.toByte(), wire[9])
    }

    @Test
    fun voiceControlPayloadHasTwoRequiredFields() {
        // { command = 1, opt = 2 } → 08 01 10 02
        val payload = CarPlusProtocol.voiceControlRequest(1, 2)
        assertEquals(4, payload.size)
        assertEquals(0x08.toByte(), payload[0])
        assertEquals(0x01.toByte(), payload[1])
        assertEquals(0x10.toByte(), payload[2])
        assertEquals(0x02.toByte(), payload[3])
    }

    @Test
    fun actionsMapToExpectedHardKeys() {
        assertEquals(
            CarPlusProtocol.HardKey.SEEK_SUB,
            HandlebarDispatch.commandOf(HbAction.KNOB_BACK)!!.code,
        )
        assertEquals(
            CarPlusProtocol.HardKey.OK,
            HandlebarDispatch.commandOf(HbAction.SELECT)!!.code,
        )
        assertEquals(
            CarPlusProtocol.HardKey.MOVE_LEFT,
            HandlebarDispatch.commandOf(HbAction.DPAD_LEFT)!!.code,
        )
        assertEquals(
            HandlebarDispatch.Command.Kind.VOICE,
            HandlebarDispatch.commandOf(HbAction.ASSISTANT)!!.kind,
        )
        assertNull(HandlebarDispatch.commandOf(HbAction.NONE))
    }

    @Test
    fun gestureDefaultsMatchUniversalThreeControlModel() {
        assertEquals(HbAction.KNOB_BACK, HbGesture.NAV_BACK.default)
        assertEquals(HbAction.KNOB_FORWARD, HbGesture.NAV_FWD.default)
        assertEquals(HbAction.SELECT, HbGesture.SELECT.default)
        assertEquals(HbAction.DPAD_LEFT, HbGesture.NAV_BACK_2.default)
        assertEquals(HbAction.DPAD_RIGHT, HbGesture.NAV_FWD_2.default)
        assertEquals(HbAction.BACK, HbGesture.SELECT_2.default)
    }
}
