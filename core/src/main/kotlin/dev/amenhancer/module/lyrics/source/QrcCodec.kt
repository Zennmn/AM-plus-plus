package dev.amenhancer.module.lyrics.source

import dev.amenhancer.module.lyrics.TtmlInputPolicy
import java.io.ByteArrayOutputStream
import java.util.zip.Inflater

/**
 * Decodes Tencent QRC hex payloads (custom 3DES + zlib) to UTF-8 text.
 * Standard JCE DES cannot be used because Tencent's QRC cipher preserves the
 * non-standard bit order, S-box entries and PC-2 D-half offset from its C origin.
 */
internal object QrcCodec {
    private val SBOX_1 = intArrayOf(
        14, 4, 13, 1, 2, 15, 11, 8, 3, 10, 6, 12, 5, 9, 0, 7,
        0, 15, 7, 4, 14, 2, 13, 1, 10, 6, 12, 11, 9, 5, 3, 8,
        4, 1, 14, 8, 13, 6, 2, 11, 15, 12, 9, 7, 3, 10, 5, 0,
        15, 12, 8, 2, 4, 9, 1, 7, 5, 11, 3, 14, 10, 0, 6, 13,
    )
    private val SBOX_2 = intArrayOf(
        15, 1, 8, 14, 6, 11, 3, 4, 9, 7, 2, 13, 12, 0, 5, 10,
        3, 13, 4, 7, 15, 2, 8, 15, 12, 0, 1, 10, 6, 9, 11, 5,
        0, 14, 7, 11, 10, 4, 13, 1, 5, 8, 12, 6, 9, 3, 2, 15,
        13, 8, 10, 1, 3, 15, 4, 2, 11, 6, 7, 12, 0, 5, 14, 9,
    )
    private val SBOX_3 = intArrayOf(
        10, 0, 9, 14, 6, 3, 15, 5, 1, 13, 12, 7, 11, 4, 2, 8,
        13, 7, 0, 9, 3, 4, 6, 10, 2, 8, 5, 14, 12, 11, 15, 1,
        13, 6, 4, 9, 8, 15, 3, 0, 11, 1, 2, 12, 5, 10, 14, 7,
        1, 10, 13, 0, 6, 9, 8, 7, 4, 15, 14, 3, 11, 5, 2, 12,
    )
    private val SBOX_4 = intArrayOf(
        7, 13, 14, 3, 0, 6, 9, 10, 1, 2, 8, 5, 11, 12, 4, 15,
        13, 8, 11, 5, 6, 15, 0, 3, 4, 7, 2, 12, 1, 10, 14, 9,
        10, 6, 9, 0, 12, 11, 7, 13, 15, 1, 3, 14, 5, 2, 8, 4,
        3, 15, 0, 6, 10, 10, 13, 8, 9, 4, 5, 11, 12, 7, 2, 14,
    )
    private val SBOX_5 = intArrayOf(
        2, 12, 4, 1, 7, 10, 11, 6, 8, 5, 3, 15, 13, 0, 14, 9,
        14, 11, 2, 12, 4, 7, 13, 1, 5, 0, 15, 10, 3, 9, 8, 6,
        4, 2, 1, 11, 10, 13, 7, 8, 15, 9, 12, 5, 6, 3, 0, 14,
        11, 8, 12, 7, 1, 14, 2, 13, 6, 15, 0, 9, 10, 4, 5, 3,
    )
    private val SBOX_6 = intArrayOf(
        12, 1, 10, 15, 9, 2, 6, 8, 0, 13, 3, 4, 14, 7, 5, 11,
        10, 15, 4, 2, 7, 12, 9, 5, 6, 1, 13, 14, 0, 11, 3, 8,
        9, 14, 15, 5, 2, 8, 12, 3, 7, 0, 4, 10, 1, 13, 11, 6,
        4, 3, 2, 12, 9, 5, 15, 10, 11, 14, 1, 7, 6, 0, 8, 13,
    )
    private val SBOX_7 = intArrayOf(
        4, 11, 2, 14, 15, 0, 8, 13, 3, 12, 9, 7, 5, 10, 6, 1,
        13, 0, 11, 7, 4, 9, 1, 10, 14, 3, 5, 12, 2, 15, 8, 6,
        1, 4, 11, 13, 12, 3, 7, 14, 10, 15, 6, 8, 0, 5, 9, 2,
        6, 11, 13, 8, 1, 4, 10, 7, 9, 5, 0, 15, 14, 2, 3, 12,
    )
    private val SBOX_8 = intArrayOf(
        13, 2, 8, 4, 6, 15, 11, 1, 10, 9, 3, 14, 5, 0, 12, 7,
        1, 15, 13, 8, 10, 3, 7, 4, 12, 5, 6, 11, 0, 14, 9, 2,
        7, 11, 4, 1, 9, 12, 14, 2, 0, 6, 10, 13, 15, 3, 5, 8,
        2, 1, 14, 7, 4, 10, 8, 13, 15, 12, 9, 0, 3, 5, 6, 11,
    )
    private val P_BOX = intArrayOf(
        15, 6, 19, 20, 28, 11, 27, 16, 0, 14, 22, 25, 4, 17, 30, 9,
        1, 7, 23, 13, 31, 26, 2, 8, 18, 12, 29, 5, 21, 10, 3, 24,
    )
    private val KEY_RND_SHIFT = intArrayOf(1, 1, 2, 2, 2, 2, 2, 2, 1, 2, 2, 2, 2, 2, 2, 1)
    private val KEY_PERM_C = intArrayOf(
        56, 48, 40, 32, 24, 16, 8, 0, 57, 49, 41, 33, 25, 17,
        9, 1, 58, 50, 42, 34, 26, 18, 10, 2, 59, 51, 43, 35,
    )
    private val KEY_PERM_D = intArrayOf(
        62, 54, 46, 38, 30, 22, 14, 6, 61, 53, 45, 37, 29, 21,
        13, 5, 60, 52, 44, 36, 28, 20, 12, 4, 27, 19, 11, 3,
    )
    private val KEY_COMPRESSION = intArrayOf(
        13, 16, 10, 23, 0, 4, 2, 27, 14, 5, 20, 9, 22, 18, 11, 3,
        25, 7, 15, 6, 26, 19, 12, 1, 40, 51, 30, 36, 46, 54, 29, 39,
        50, 44, 32, 47, 43, 48, 38, 55, 33, 52, 45, 41, 49, 35, 28, 31,
    )

    private val SCHEDULE_1 = setupKey("!@#)(NHL".toByteArray(Charsets.US_ASCII), decrypt = true)
    private val SCHEDULE_2 = setupKey("123ZXC!@".toByteArray(Charsets.US_ASCII), decrypt = false)
    private val SCHEDULE_3 = setupKey("!@#)(*$%".toByteArray(Charsets.US_ASCII), decrypt = true)

    fun decrypt(hex: String, maxOutputBytes: Int = TtmlInputPolicy.MAX_TTML_BYTES): String? {
        val trimmed = hex.trim()
        if (trimmed.length < 16 || trimmed.length % 16 != 0) return null
        val data = parseHex(trimmed) ?: return null
        applySchedule(data, SCHEDULE_1)
        applySchedule(data, SCHEDULE_2)
        applySchedule(data, SCHEDULE_3)
        return inflate(data, maxOutputBytes)?.toString(Charsets.UTF_8)
    }

    private fun parseHex(hex: String): ByteArray? {
        val bytes = ByteArray(hex.length / 2)
        for (i in bytes.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            bytes[i] = ((hi shl 4) or lo).toByte()
        }
        return bytes
    }

    private fun inflate(data: ByteArray, maxOutputBytes: Int): ByteArray? {
        val inflater = Inflater()
        return try {
            inflater.setInput(data)
            val output = ByteArrayOutputStream()
            val chunk = ByteArray(4096)
            while (!inflater.finished()) {
                val count = inflater.inflate(chunk)
                if (count > 0) {
                    if (count > maxOutputBytes - output.size()) return null
                    output.write(chunk, 0, count)
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    return null
                }
            }
            output.takeIf { it.size() > 0 }?.toByteArray()
        } catch (_: Exception) {
            null
        } finally {
            inflater.end()
        }
    }

    private fun applySchedule(data: ByteArray, schedule: Array<IntArray>) {
        val state = IntArray(2)
        var offset = 0
        while (offset < data.size) {
            ip(state, data, offset)
            for (round in 0 until 15) {
                val previous = state[1]
                state[1] = f(state[1], schedule[round]) xor state[0]
                state[0] = previous
            }
            state[0] = f(state[1], schedule[15]) xor state[0]
            invIp(state, data, offset)
            offset += 8
        }
    }

    private fun bitNum(data: ByteArray, offset: Int, b: Int, c: Int): Int {
        val byte = data[offset + (b / 32) * 4 + 3 - (b % 32) / 8].toInt() and 0xFF
        return ((byte ushr (7 - (b % 8))) and 0x01) shl c
    }

    private fun bitNumIntR(a: Int, b: Int, c: Int): Int = ((a ushr (31 - b)) and 0x01) shl c

    private fun bitNumIntL(a: Int, b: Int, c: Int): Int = ((a shl b) and Int.MIN_VALUE) ushr c

    private fun sboxBit(a: Int): Int = (a and 0x20) or ((a and 0x1F) ushr 1) or ((a and 0x01) shl 4)

    private fun ip(state: IntArray, data: ByteArray, offset: Int) {
        var left = 0
        var right = 0
        for (k in 0..3) {
            val leftBase = 57 + k * 2
            val rightBase = 56 + k * 2
            for (m in 0..7) {
                val shift = 31 - (k * 8 + m)
                left = left or bitNum(data, offset, leftBase - m * 8, shift)
                right = right or bitNum(data, offset, rightBase - m * 8, shift)
            }
        }
        state[0] = left
        state[1] = right
    }

    private fun invIp(state: IntArray, out: ByteArray, offset: Int) {
        val s0 = state[0]
        val s1 = state[1]
        for (bit in 7 downTo 0) {
            val value = bitNumIntR(s1, bit, 7) or
                bitNumIntR(s0, bit, 6) or
                bitNumIntR(s1, bit + 8, 5) or
                bitNumIntR(s0, bit + 8, 4) or
                bitNumIntR(s1, bit + 16, 3) or
                bitNumIntR(s0, bit + 16, 2) or
                bitNumIntR(s1, bit + 24, 1) or
                bitNumIntR(s0, bit + 24, 0)
            out[offset + (bit xor 4)] = value.toByte()
        }
    }

    private fun f(state: Int, key: IntArray): Int {
        val t1 = bitNumIntL(state, 31, 0) or
            ((state and 0xF0000000.toInt()) ushr 1) or
            bitNumIntL(state, 4, 5) or
            bitNumIntL(state, 3, 6) or
            ((state and 0x0F000000) ushr 3) or
            bitNumIntL(state, 8, 11) or
            bitNumIntL(state, 7, 12) or
            ((state and 0x00F00000) ushr 5) or
            bitNumIntL(state, 12, 17) or
            bitNumIntL(state, 11, 18) or
            ((state and 0x000F0000) ushr 7) or
            bitNumIntL(state, 16, 23)
        val t2 = bitNumIntL(state, 15, 0) or
            ((state and 0x0000F000) shl 15) or
            bitNumIntL(state, 20, 5) or
            bitNumIntL(state, 19, 6) or
            ((state and 0x00000F00) shl 13) or
            bitNumIntL(state, 24, 11) or
            bitNumIntL(state, 23, 12) or
            ((state and 0x000000F0) shl 11) or
            bitNumIntL(state, 28, 17) or
            bitNumIntL(state, 27, 18) or
            ((state and 0x0000000F) shl 9) or
            bitNumIntL(state, 0, 23)

        val l0 = ((t1 ushr 24) and 0xFF) xor key[0]
        val l1 = ((t1 ushr 16) and 0xFF) xor key[1]
        val l2 = ((t1 ushr 8) and 0xFF) xor key[2]
        val l3 = ((t2 ushr 24) and 0xFF) xor key[3]
        val l4 = ((t2 ushr 16) and 0xFF) xor key[4]
        val l5 = ((t2 ushr 8) and 0xFF) xor key[5]

        val substituted = (SBOX_1[sboxBit(l0 ushr 2)] shl 28) or
            (SBOX_2[sboxBit(((l0 and 0x03) shl 4) or (l1 ushr 4))] shl 24) or
            (SBOX_3[sboxBit(((l1 and 0x0F) shl 2) or (l2 ushr 6))] shl 20) or
            (SBOX_4[sboxBit(l2 and 0x3F)] shl 16) or
            (SBOX_5[sboxBit(l3 ushr 2)] shl 12) or
            (SBOX_6[sboxBit(((l3 and 0x03) shl 4) or (l4 ushr 4))] shl 8) or
            (SBOX_7[sboxBit(((l4 and 0x0F) shl 2) or (l5 ushr 6))] shl 4) or
            SBOX_8[sboxBit(l5 and 0x3F)]

        var permuted = 0
        for (i in P_BOX.indices) {
            permuted = permuted or bitNumIntL(substituted, P_BOX[i], i)
        }
        return permuted
    }

    private fun setupKey(key: ByteArray, decrypt: Boolean): Array<IntArray> {
        val schedule = Array(16) { IntArray(6) }
        var c = 0
        var d = 0
        for (i in 0 until 28) {
            val shift = 31 - i
            c = c or bitNum(key, 0, KEY_PERM_C[i], shift)
            d = d or bitNum(key, 0, KEY_PERM_D[i], shift)
        }
        for (round in 0 until 16) {
            val shift = KEY_RND_SHIFT[round]
            c = ((c shl shift) or (c ushr (28 - shift))) and 0xFFFFFFF0.toInt()
            d = ((d shl shift) or (d ushr (28 - shift))) and 0xFFFFFFF0.toInt()
            val slot = schedule[if (decrypt) 15 - round else round]
            for (j in 0 until 24) {
                slot[j / 8] = slot[j / 8] or bitNumIntR(c, KEY_COMPRESSION[j], 7 - (j % 8))
            }
            for (j in 24 until 48) {
                slot[j / 8] = slot[j / 8] or bitNumIntR(d, KEY_COMPRESSION[j] - 27, 7 - (j % 8))
            }
        }
        return schedule
    }
}
