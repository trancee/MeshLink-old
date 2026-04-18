package io.meshlink.util

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class HexUtilTest {

    // --- Batch 9 Cycle 2: HexUtil round-trip correctness ---

    @Test
    fun toHexAndHexToBytesRoundTrip() {
        // Empty
        assertEquals("", ByteArray(0).toHex())
        assertContentEquals(ByteArray(0), "".toBytes())

        // Single byte edge cases
        assertEquals("00", byteArrayOf(0x00).toHex())
        assertEquals("0f", byteArrayOf(0x0F).toHex())
        assertEquals("f0", byteArrayOf(0xF0.toByte()).toHex())
        assertEquals("ff", byteArrayOf(0xFF.toByte()).toHex())

        // Round-trip: arbitrary 12-byte peer ID
        val peerId = ByteArray(12) { (0xA0 + it).toByte() }
        val hex = peerId.toHex()
        assertEquals(24, hex.length)
        assertContentEquals(peerId, hex.toBytes())

        // Round-trip: all-zero
        val zeros = ByteArray(16)
        assertContentEquals(zeros, zeros.toHex().toBytes())

        // Round-trip: all-FF
        val ffs = ByteArray(12) { 0xFF.toByte() }
        assertContentEquals(ffs, ffs.toHex().toBytes())
    }

    // --- Coverage: uppercase hex chars + invalid char branches ---

    @Test
    fun toBytesHandlesUppercaseHexChars() {
        val upper = "AABBCCDD"
        val expected = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte())
        assertContentEquals(expected, upper.toBytes())

        // Mixed case
        val mixed = "aAbBcCdD"
        assertContentEquals(expected, mixed.toBytes())
    }

    @Test
    fun toBytesThrowsOnInvalidHexChar() {
        assertFailsWith<IllegalArgumentException> {
            "ZZZZ".toBytes()
        }
        assertFailsWith<IllegalArgumentException> {
            "0g".toBytes()
        }
    }
}
