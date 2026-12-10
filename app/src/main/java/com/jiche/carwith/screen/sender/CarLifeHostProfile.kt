// SPDX-License-Identifier: AGPL-3.0-or-later
package com.jiche.carwith.screen.sender

/**
 * Protocol traits of the installed phone-side CarLife host.
 *
 * CarWith 4.1 keeps VIDEO..DATA closed until it has seen the HU version, so the
 * version handshake must run while CMD is the only open channel. Legacy hosts
 * (Baidu CarLife+, OPPO Car+) keep the old 3.0 path.
 */
data class CarLifeHostProfile(
    val id: String,
    val protocolMajor: Int,
    val protocolMinor: Int,
    val defersChannels: Boolean,
    val officialDeviceInfo: Boolean = false,
) {
    val versionLabel: String get() = "$protocolMajor.$protocolMinor"

    companion object {
        val LEGACY = CarLifeHostProfile(
            id = "legacy",
            protocolMajor = 3,
            protocolMinor = 0,
            defersChannels = false,
        )

        val XIAOMI_41 = CarLifeHostProfile(
            id = "xiaomi-41",
            protocolMajor = 4,
            protocolMinor = 1,
            defersChannels = true,
            officialDeviceInfo = true,
        )
    }
}
