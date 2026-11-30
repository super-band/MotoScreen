package com.jiche.carwith.screen

import java.io.ByteArrayOutputStream

/**
 * H.264 Annex-B helper for the direct path.
 *
 * Adapted from MoreLife's NalUtil (MIT, Copyright (c) 2026 ming).
 * Normalizes AVCC/Annex-B, finds IDR frames and caches SPS/PPS so a
 * direct-forwarded keyframe can always initialize the bike decoder.
 */
object H264Nal {
    const val TYPE_IDR = 5
    const val TYPE_SPS = 7
    const val TYPE_PPS = 8

    private val START_CODE = byteArrayOf(0, 0, 0, 1)

    fun startsWithStartCode(data: ByteArray, length: Int): Boolean {
        if (length >= 4 && data[0].toInt() == 0 && data[1].toInt() == 0 &&
            data[2].toInt() == 0 && data[3].toInt() == 1
        ) return true
        return length >= 3 && data[0].toInt() == 0 && data[1].toInt() == 0 &&
            data[2].toInt() == 1
    }

    fun normalize(data: ByteArray, length: Int): ByteArray {
        if (startsWithStartCode(data, length)) {
            return if (length == data.size) data else data.copyOf(length)
        }
        return convertAvcc(data, length) ?: if (length == data.size) data else data.copyOf(length)
    }

    private fun convertAvcc(data: ByteArray, length: Int): ByteArray? {
        val out = ByteArrayOutputStream(length + 16)
        var index = 0
        var count = 0
        while (index + 4 <= length) {
            val size = ((data[index].toInt() and 0xff) shl 24) or
                ((data[index + 1].toInt() and 0xff) shl 16) or
                ((data[index + 2].toInt() and 0xff) shl 8) or
                (data[index + 3].toInt() and 0xff)
            index += 4
            if (size <= 0 || index + size > length) return null
            out.write(START_CODE)
            out.write(data, index, size)
            index += size
            count++
        }
        if (index != length || count == 0) return null
        return out.toByteArray()
    }

    private inline fun forEachNal(
        data: ByteArray,
        length: Int,
        action: (type: Int, start: Int, end: Int) -> Unit,
    ) {
        var cursor = 0
        var nalStart = -1
        while (cursor + 3 <= length) {
            val isStart = data[cursor].toInt() == 0 &&
                data[cursor + 1].toInt() == 0 &&
                data[cursor + 2].toInt() == 1
            if (isStart) {
                if (nalStart >= 0 && cursor > nalStart) {
                    action(data[nalStart].toInt() and 0x1f, nalStart, cursor)
                }
                nalStart = cursor + 3
                cursor += 3
            } else {
                cursor++
            }
        }
        if (nalStart >= 0 && nalStart < length) {
            action(data[nalStart].toInt() and 0x1f, nalStart, length)
        }
    }

    fun hasIdr(data: ByteArray, length: Int): Boolean {
        var found = false
        forEachNal(data, length) { type, _, _ ->
            if (type == TYPE_IDR) found = true
        }
        return found
    }

    fun hasSps(data: ByteArray, length: Int): Boolean {
        var found = false
        forEachNal(data, length) { type, _, _ ->
            if (type == TYPE_SPS) found = true
        }
        return found
    }

    /** SPS + PPS, each with a 4-byte Annex-B start code. */
    fun paramSets(data: ByteArray, length: Int): ByteArray? {
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        forEachNal(data, length) { type, start, end ->
            when (type) {
                TYPE_SPS -> if (sps == null) sps = slice(start, end, data)
                TYPE_PPS -> if (pps == null) pps = slice(start, end, data)
            }
        }
        val s = sps ?: return null
        val p = pps ?: return null
        val out = ByteArray(4 + s.size + 4 + p.size)
        START_CODE.copyInto(out, 0)
        s.copyInto(out, 4)
        START_CODE.copyInto(out, 4 + s.size)
        p.copyInto(out, 8 + s.size)
        return out
    }

    private fun slice(start: Int, end: Int, data: ByteArray): ByteArray {
        var last = end
        while (last > start && data[last - 1].toInt() == 0) last--
        return data.copyOfRange(start, last)
    }
}
