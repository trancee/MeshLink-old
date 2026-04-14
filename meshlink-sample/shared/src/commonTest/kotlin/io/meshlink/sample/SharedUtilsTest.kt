package io.meshlink.sample

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SharedUtilsTest {

    // ── toHex ────────────────────────────────────────────────────

    @Test
    fun toHexEmptyArray() {
        assertEquals("", ByteArray(0).toHex())
    }

    @Test
    fun toHexSingleByte() {
        assertEquals("ff", byteArrayOf(-1).toHex())
        assertEquals("00", byteArrayOf(0).toHex())
        assertEquals("0a", byteArrayOf(10).toHex())
    }

    @Test
    fun toHexMultipleBytes() {
        assertEquals("0102030405060708090a0b0c", ByteArray(12) { (it + 1).toByte() }.toHex())
    }

    // ── hexToBytes ───────────────────────────────────────────────

    @Test
    fun hexToBytesRoundTrip() {
        val original = ByteArray(12) { (it * 17).toByte() }
        val hex = original.toHex()
        val parsed = hex.hexToBytes()
        assertNotNull(parsed)
        assertContentEquals(original, parsed)
    }

    @Test
    fun hexToBytesUpperCase() {
        val result = "ABCDEF".hexToBytes()
        assertNotNull(result)
        assertContentEquals(byteArrayOf(0xAB.toByte(), 0xCD.toByte(), 0xEF.toByte()), result)
    }

    @Test
    fun hexToBytesOddLengthReturnsNull() {
        assertNull("abc".hexToBytes())
    }

    @Test
    fun hexToBytesInvalidCharsReturnsNull() {
        assertNull("zzzz".hexToBytes())
    }

    @Test
    fun hexToBytesEmptyString() {
        val result = "".hexToBytes()
        assertNotNull(result)
        assertEquals(0, result.size)
    }

    // ── formatBytes ──────────────────────────────────────────────

    @Test
    fun formatBytesSmall() {
        assertEquals("0 B", formatBytes(0))
        assertEquals("512 B", formatBytes(512))
        assertEquals("1023 B", formatBytes(1023))
    }

    @Test
    fun formatBytesKilobytes() {
        assertEquals("1.0 KB", formatBytes(1024))
        assertEquals("1.5 KB", formatBytes(1536))
    }

    @Test
    fun formatBytesMegabytes() {
        assertEquals("1.0 MB", formatBytes(1_048_576))
        assertEquals("2.5 MB", formatBytes(2_621_440))
    }

    // ── pad2 ─────────────────────────────────────────────────────

    @Test
    fun pad2SingleDigit() {
        assertEquals("00", 0L.pad2())
        assertEquals("05", 5L.pad2())
        assertEquals("09", 9L.pad2())
    }

    @Test
    fun pad2DoubleDigit() {
        assertEquals("10", 10L.pad2())
        assertEquals("59", 59L.pad2())
    }

    // ── padVisual ────────────────────────────────────────────────

    @Test
    fun padVisualPlainString() {
        assertEquals("abc   ", "abc".padVisual(6))
    }

    @Test
    fun padVisualWithAnsiCodes() {
        val ansi = "\u001B[31mred\u001B[0m"
        val padded = ansi.padVisual(6)
        // "red" is 3 visible chars → 3 spaces of padding
        assertEquals(ansi + "   ", padded)
    }

    // ── formatDouble ─────────────────────────────────────────────

    @Test
    fun formatDoubleTwoDecimals() {
        assertEquals("3.14", "%.2f".formatDouble(3.14))
    }

    @Test
    fun formatDoubleFourDecimals() {
        assertEquals("1.0000", "%.4f".formatDouble(1.0))
    }

    // ── File envelope ────────────────────────────────────────────

    @Test
    fun fileEnvelopeRoundTrip() {
        val fileName = "photo.jpg"
        val fileBytes = ByteArray(256) { it.toByte() }
        val envelope = buildFileEnvelope(fileName, fileBytes)
        val parsed = parseFileEnvelope(envelope)
        assertNotNull(parsed)
        assertEquals(fileName, parsed.first)
        assertContentEquals(fileBytes, parsed.second)
    }

    @Test
    fun fileEnvelopeEmptyFile() {
        val envelope = buildFileEnvelope("empty.txt", ByteArray(0))
        val parsed = parseFileEnvelope(envelope)
        assertNotNull(parsed)
        assertEquals("empty.txt", parsed.first)
        assertEquals(0, parsed.second.size)
    }

    @Test
    fun parseFileEnvelopeTooShort() {
        assertNull(parseFileEnvelope(ByteArray(3)))
    }

    @Test
    fun parseFileEnvelopeWrongMagic() {
        assertNull(parseFileEnvelope(byteArrayOf(0x00, 0x00, 0x00, 0x00)))
    }

    @Test
    fun parseFileEnvelopeTruncatedName() {
        // Magic correct but name length exceeds payload
        val envelope = buildFileEnvelope("test.txt", ByteArray(10))
        // Truncate to just the header
        assertNull(parseFileEnvelope(envelope.copyOfRange(0, 4)))
    }
}
