// SPDX-License-Identifier: AGPL-3.0-or-later
// CarLife HU-side wire protocol adapted from CarPToCarL (MIT, Copyright (c) 2026 lizhihua).
package com.jiche.carwith.screen.carplus

import com.jiche.carwith.screen.sender.CarLifeHostProfile
import java.io.ByteArrayOutputStream

/**
 * Minimal CarLife head-unit protocol used by the local OPPO Car+ bridge.
 *
 * Car+ exposes the standard CarLife sender on loopback while its CarLife wireless
 * connection page is active. OpenCfMoto connects as the head unit, negotiates the
 * legacy plaintext 3.0 profile, and receives the same H.264 Annex-B stream Car+
 * would normally send to a real CarLife dashboard.
 */
internal object CarPlusProtocol {
    const val PORT_CMD = 7240
    const val PORT_VIDEO = 8240
    const val PORT_MEDIA = 9240
    const val PORT_TTS = 9241
    const val PORT_VR = 9242
    const val PORT_TOUCH = 9340
    const val PORT_DATA = 9440

    val PORTS = intArrayOf(
        PORT_CMD,
        PORT_VIDEO,
        PORT_MEDIA,
        PORT_TTS,
        PORT_VR,
        PORT_TOUCH,
        PORT_DATA,
    )

    const val HU_PROTOCOL_VERSION = 98305
    const val MD_VERSION_MATCH = 65538
    const val HU_STATISTICS = 98343
    const val MD_INFO = 65540
    const val HU_INFO = 98307
    const val HU_AUTHEN_REQUEST = 98376
    const val MD_AUTHEN_RESPONSE = 65609
    const val HU_AUTHEN_RESULT = 98378
    const val MD_AUTHEN_RESULT = 65611
    const val HU_AUTHEN_ACK = 98380
    const val HU_VIDEO_ENC_INIT = 98311
    const val VIDEO_ENC_START = 98313
    const val MD_VIDEO_ENC_INIT = 65544
    const val VIDEO_ENC_DONE = 65551
    const val HU_FEATURE_CONFIG = 98386
    const val MD_FEATURE_CONFIG = 65617
    const val MD_FEATURE_CONFIG_DONE = 65570
    const val MD_MODULE_STATUS = 65574
    const val HU_MODULE_CONTROL = 98344
    const val HEARTBEAT = 131074

    const val TOUCH_ACTION = 425985
    const val TOUCH_DOWN = 425986
    const val TOUCH_UP = 425987
    const val TOUCH_MOVE = 425988

    // 车机硬键（HU → MD，走 :9340 touch 控制通道）。载荷 CarlifeCarHardKeyCode{keycode=1}。
    // 键值来自官方车机端 SDK CommonParams（CarLife-Android-Vehicle）。
    const val TOUCH_CAR_HARD_KEY_CODE = 425992 // 0x00068008
    // 车机语音控制（HU → MD，走 :7240 cmd 通道），1.2.78 起替代 0x68008 的 VR_START。
    const val HU_VOICE_CONTROL = 65638 // 0x00010066

    /** CarLife 硬键值 —— 与车机端 SDK CommonParams 一致。 */
    object HardKey {
        const val HOME = 0x01
        const val BACK = 0x0E
        const val SEEK_SUB = 0x0F // 上一曲 / 后退
        const val SEEK_ADD = 0x10 // 下一曲 / 前进
        const val MUTE = 0x13
        const val OK = 0x14
        const val MOVE_LEFT = 0x15
        const val MOVE_RIGHT = 0x16
        const val MOVE_UP = 0x17
        const val MOVE_DOWN = 0x18
        const val MEDIA_START = 0x1F // 播放（幂等）
        const val MEDIA_STOP = 0x20 // 暂停（幂等）
        const val VR_START = 0x21 // 起语音识别
        const val VR_STOP = 0x22 // 停语音识别
    }

    val MD_IGNORED_IDS = intArrayOf(65560, 65563)

    fun command(serviceType: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(8 + payload.size)
        out[0] = (payload.size ushr 8).toByte()
        out[1] = payload.size.toByte()
        out[4] = (serviceType ushr 24).toByte()
        out[5] = (serviceType ushr 16).toByte()
        out[6] = (serviceType ushr 8).toByte()
        out[7] = serviceType.toByte()
        payload.copyInto(out, 8)
        return out
    }

    /**
     * The profile decides the wire version. Legacy senders stay on 3.0; CarWith
     * 4.1 negotiates 4.1 and defers VIDEO..DATA until this frame is received.
     */
    fun version(profile: com.jiche.carwith.screen.sender.CarLifeHostProfile): ByteArray =
        varint(1, profile.protocolMajor) + varint(2, profile.protocolMinor)

    /** Legacy 3.0 handshake, retained for callers and tests outside the profile path. */
    fun version(): ByteArray = version(com.jiche.carwith.screen.sender.CarLifeHostProfile.LEGACY)

    fun statistics(): ByteArray =
        text(1, "12345678") +
            text(2, "4.0.0") +
            varint(3, 16) +
            text(4, "20029999")

    /** The first eight CarlifeDeviceInfo fields are sufficient for the legacy HU path. */
    fun headUnitInfo(display: String): ByteArray = headUnitInfo(display, CarLifeHostProfile.LEGACY)

    /**
     * CarWith reads the official CarlifeDeviceInfo field numbers. Legacy senders keep
     * the older simplified layout so their verified behavior does not change.
     */
    fun headUnitInfo(
        display: String,
        profile: com.jiche.carwith.screen.sender.CarLifeHostProfile,
    ): ByteArray {
        if (!profile.officialDeviceInfo) {
            return text(1, "Android") +
                text(2, "sm8750") +
                text(3, "unknown") +
                text(4, "OPPO") +
                text(5, "arm64-v8a") +
                text(6, "arm64-v8a") +
                text(7, "MOTO") +
                text(8, display)
        }
        fun field(value: String?): String = value ?: ""
        return text(1, "Android") +
            text(2, field(android.os.Build.BOARD)) +
            text(3, field(android.os.Build.BOOTLOADER)) +
            text(4, field(android.os.Build.BRAND)) +
            text(5, field(android.os.Build.CPU_ABI)) +
            text(6, field(android.os.Build.CPU_ABI2)) +
            text(7, field(android.os.Build.DEVICE)) +
            text(8, field(android.os.Build.DISPLAY)) +
            text(9, field(android.os.Build.FINGERPRINT)) +
            text(10, field(android.os.Build.HARDWARE)) +
            text(11, field(android.os.Build.HOST)) +
            text(12, "carlocal") +
            text(13, field(android.os.Build.MANUFACTURER)) +
            text(14, field(android.os.Build.MODEL)) +
            text(15, field(android.os.Build.PRODUCT))
    }

    fun featureConfig(): ByteArray {
        val items = listOf(
            text(1, "I_FRAME_INTERVAL") + varint(2, 20),
            text(1, "CONNECT_TYPE") + varint(2, 5),
            // Keep the sender's resolution option; 1280 is sharper when downscaled to 800.
            // Large map UI is handled by CarWith's own map-size setting, not by lowering the source.
            text(1, "DISABLE_RESOLUTION_OPTION") + varint(2, 0),
            text(1, "CONTENT_ENCRYPTION") + varint(2, 0),
            text(1, "MEDIA_LYRIC_SUPPORT") + varint(2, 1),
        )
        var out = varint(1, items.size)
        for (item in items) out += bytes(2, item)
        out += varint(3, 0)
        out += text(4, "MOTO")
        out += text(5, "02:00:00:00:00:00")
        return out
    }

    /**
     * HU→MD 编码参数申请（98311）。
     *
     * `CarlifeVideoEncoderInfo` 共 9 个字段（CarPToCarL 对 CarLife+ 8.8.5 逆向实证）：
     * ```
     * 1 width  int32 | 2 height int32 | 3 frameRate int32
     * 4 saveAreaWidth int32 | 5 saveAreaHeight int32 | 6 saveAreaX int32 | 7 saveAreaY int32
     * 8 drawUIOutsideSafeArea bool | 9 needAdapterScreen bool
     * ```
     * 字段 4~9 会被打包进厂商适配层的 `carlife_encode_format`，由厂商层决定最终
     * `MediaFormat` 的 width/height（返回非 null 时覆盖引擎自己算的值）。只发
     * width/height 时厂商层拿不到「车机真实画布 / 安全区 / 是否需适配」，会按自己的
     * 规则定尺寸——小米 CarWith 实测回 480x1280 竖屏流。
     *
     * @param needAdapterScreen 车机画面比例与编码比例不一致时请引擎做适配（等比，不拉伸）
     * @param saveArea 车机安全区 [宽, 高, x, y]；null 表示不声明
     * @param drawUIOutsideSafeArea 允许 UI 画出安全区
     */
    fun videoEncoderInfo(
        width: Int,
        height: Int,
        fps: Int,
        needAdapterScreen: Boolean = true,
        saveArea: IntArray? = null,
        drawUIOutsideSafeArea: Boolean = false,
    ): ByteArray {
        var out = varint(1, width) + varint(2, height) + varint(3, fps)
        if (saveArea != null && saveArea.size == 4) {
            out += varint(4, saveArea[0]) +
                varint(5, saveArea[1]) +
                varint(6, saveArea[2]) +
                varint(7, saveArea[3])
        }
        if (drawUIOutsideSafeArea) out += varint(8, 1)
        if (needAdapterScreen) out += varint(9, 1)
        return out
    }

    fun authenRequest(randomValue: String): ByteArray =
        text(1, randomValue)

    fun authenResult(success: Boolean): ByteArray =
        varint(1, if (success) 1 else 0)

    fun moduleControl(ids: List<Int>): ByteArray {
        var out = varint(1, ids.size)
        for (id in ids) out += bytes(2, varint(1, id) + varint(2, 1))
        return out
    }

    fun touch(action: Int, x: Int, y: Int): ByteArray =
        varint(1, action) + varint(2, x.coerceAtLeast(0)) + varint(3, y.coerceAtLeast(0))

    fun touchPoint(x: Int, y: Int): ByteArray =
        varint(1, x.coerceAtLeast(0)) + varint(2, y.coerceAtLeast(0))

    /** 车机硬键：`CarlifeCarHardKeyCode{ keycode = 1 }`，键值见 [HardKey]。 */
    fun carHardKeyCode(keycode: Int): ByteArray = varint(1, keycode)

    /** 车机语音控制：`CarlifeVoiceControlRequest{ command = 1, opt = 2 }`（两字段均 required）。 */
    fun voiceControlRequest(command: Int, opt: Int): ByteArray =
        varint(1, command) + varint(2, opt)

    /** 解析 protobuf length-delimited 字符串字段（field → UTF-8 文本），用于诊断日志。 */
    fun readTextFields(payload: ByteArray, maxFields: Int = 32): Map<Int, String> {
        val result = LinkedHashMap<Int, String>()
        var index = 0
        while (index < payload.size && result.size < maxFields) {
            val tag = readVarint(payload, index) ?: break
            index = tag.second
            val field = (tag.first ushr 3).toInt()
            val wire = (tag.first and 7L).toInt()
            when (wire) {
                0 -> {
                    val value = readVarint(payload, index) ?: break
                    index = value.second
                }
                2 -> {
                    val length = readVarint(payload, index) ?: break
                    index = length.second
                    val end = (index + length.first).coerceAtMost(payload.size.toLong()).toInt()
                    runCatching {
                        result[field] = String(payload, index, end - index, Charsets.UTF_8)
                    }
                    index = end
                }
                1 -> index += 8
                5 -> index += 4
                else -> break
            }
        }
        return result
    }

    fun readVarints(payload: ByteArray, maxFields: Int = 16): Map<Int, Long> {
        val result = LinkedHashMap<Int, Long>()
        var index = 0
        while (index < payload.size && result.size < maxFields) {
            val tag = readVarint(payload, index) ?: break
            index = tag.second
            val field = (tag.first ushr 3).toInt()
            val wire = (tag.first and 7L).toInt()
            when (wire) {
                0 -> {
                    val value = readVarint(payload, index) ?: break
                    result[field] = value.first
                    index = value.second
                }
                2 -> {
                    val length = readVarint(payload, index) ?: break
                    index = length.second
                    val end = (index + length.first).coerceAtMost(payload.size.toLong()).toInt()
                    index = end
                }
                1 -> index += 8
                5 -> index += 4
                else -> break
            }
        }
        return result
    }

    fun parseModuleStatus(payload: ByteArray): List<Pair<Int, Int>> {
        val values = mutableListOf<Pair<Int, Int>>()
        var index = 0
        while (index < payload.size) {
            val tag = readVarint(payload, index) ?: break
            index = tag.second
            if ((tag.first ushr 3).toInt() != 2 || (tag.first and 7L).toInt() != 2) continue
            val length = readVarint(payload, index) ?: break
            index = length.second
            val end = (index + length.first).coerceAtMost(payload.size.toLong()).toInt()
            val fields = readVarints(payload.copyOfRange(index, end), 4)
            val id = fields[1]?.toInt()
            val status = fields[2]?.toInt()
            if (id != null && status != null) values += id to status
            index = end
        }
        return values
    }

    private fun readVarint(data: ByteArray, start: Int): Pair<Long, Int>? {
        var value = 0L
        var shift = 0
        var index = start
        while (index < data.size && shift <= 63) {
            val next = data[index++].toInt() and 0xff
            value = value or ((next and 0x7f).toLong() shl shift)
            if (next and 0x80 == 0) return value to index
            shift += 7
        }
        return null
    }

    private fun varint(field: Int, value: Int): ByteArray {
        var number = value.toLong()
        val out = ByteArrayOutputStream()
        writeVarint(out, field.toLong() shl 3)
        while (true) {
            val low = (number and 0x7f).toInt()
            number = number ushr 7
            if (number == 0L) {
                out.write(low)
                return out.toByteArray()
            }
            out.write(low or 0x80)
        }
    }

    private fun bytes(field: Int, value: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        writeVarint(out, ((field.toLong() shl 3) or 2L))
        writeVarint(out, value.size.toLong())
        out.write(value)
        return out.toByteArray()
    }

    private fun text(field: Int, value: String): ByteArray =
        bytes(field, value.toByteArray(Charsets.UTF_8))

    private fun writeVarint(out: ByteArrayOutputStream, input: Long) {
        var value = input
        while ((value and 0x7f.inv().toLong()) != 0L) {
            out.write(((value and 0x7f) or 0x80).toInt())
            value = value ushr 7
        }
        out.write(value.toInt() and 0x7f)
    }
}
