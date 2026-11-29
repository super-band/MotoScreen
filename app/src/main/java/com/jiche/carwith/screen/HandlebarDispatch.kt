// SPDX-License-Identifier: AGPL-3.0-or-later
// Maps a semantic handlebar action to a CarLife wire command.
package com.jiche.carwith.screen

import com.jiche.carwith.screen.carplus.CarPlusProtocol

/**
 * Translates a handlebar [HbAction] into the CarLife command that reaches the
 * phone engine. Media/navigation actions go out as hard keys on the :9340 touch
 * channel; the assistant uses the newer 0x10066 voice-control message because
 * research on CarLife+ 8.8.5 showed the 0x68008 VR_START hard key is ignored.
 */
internal object HandlebarDispatch {
    data class Command(val kind: Kind, val code: Int) {
        enum class Kind { HARD_KEY, VOICE }
    }

    /** Voice-control payload constants (CarlifeVoiceControlRequest). */
    const val VOICE_START_COMMAND = 1
    const val VOICE_START_OPT = 2

    fun commandOf(action: HbAction): Command? = when (action) {
        HbAction.KNOB_BACK -> Command(Command.Kind.HARD_KEY, CarPlusProtocol.HardKey.SEEK_SUB)
        HbAction.KNOB_FORWARD -> Command(Command.Kind.HARD_KEY, CarPlusProtocol.HardKey.SEEK_ADD)
        HbAction.SELECT -> Command(Command.Kind.HARD_KEY, CarPlusProtocol.HardKey.OK)
        HbAction.BACK -> Command(Command.Kind.HARD_KEY, CarPlusProtocol.HardKey.BACK)
        HbAction.HOME -> Command(Command.Kind.HARD_KEY, CarPlusProtocol.HardKey.HOME)
        HbAction.DPAD_UP -> Command(Command.Kind.HARD_KEY, CarPlusProtocol.HardKey.MOVE_UP)
        HbAction.DPAD_DOWN -> Command(Command.Kind.HARD_KEY, CarPlusProtocol.HardKey.MOVE_DOWN)
        HbAction.DPAD_LEFT -> Command(Command.Kind.HARD_KEY, CarPlusProtocol.HardKey.MOVE_LEFT)
        HbAction.DPAD_RIGHT -> Command(Command.Kind.HARD_KEY, CarPlusProtocol.HardKey.MOVE_RIGHT)
        HbAction.PLAY -> Command(Command.Kind.HARD_KEY, CarPlusProtocol.HardKey.MEDIA_START)
        HbAction.PAUSE -> Command(Command.Kind.HARD_KEY, CarPlusProtocol.HardKey.MEDIA_STOP)
        HbAction.ASSISTANT -> Command(Command.Kind.VOICE, VOICE_START_COMMAND)
        HbAction.NONE -> null
    }
}
