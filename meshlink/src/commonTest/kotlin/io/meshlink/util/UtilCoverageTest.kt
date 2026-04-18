package io.meshlink.util

import kotlin.test.*

/**
 * Coverage tests for util classes and functions.
 * Targets uncovered validation branches and edge cases.
 */
class UtilCoverageTest {

    // ── HexUtil Coverage Tests ───────────────────────────────────────────

    @Test
    fun testHexCharToIntInvalidCharacters() {
        // Test hexCharToInt with invalid hex characters
        val invalidHex = "XYZ"
        
        assertFailsWith<IllegalArgumentException>("Invalid hex character") {
            invalidHex.toBytes()
        }
        
        // Test with various invalid characters
        val invalidChars = "G@#$%^&*()"
        for (char in invalidChars) {
            assertFailsWith<IllegalArgumentException>("Invalid hex character") {
                char.toString().repeat(2).toBytes()
            }
        }
    }

    @Test
    fun testHexUtilValidConversions() {
        // Test valid hex conversions to ensure other branches work
        val validHex = "0123456789abcdefABCDEF"
        val bytes = validHex.toBytes()
        val roundTrip = bytes.toHex()
        
        // Should convert without error and be consistent
        assertEquals(validHex.length / 2, bytes.size)
        assertEquals(validHex.lowercase(), roundTrip)
    }

    // ── PayloadEnvelope Coverage Tests ───────────────────────────────────

    @Test
    fun testPayloadEnvelopeUnwrapUnknownEnvelopeType() {
        // Test unwrap with unknown envelope type (else branch)
        val envelope = PayloadEnvelope(
            compressor = null,
            compressionMinBytes = 128,
            compressionEnabled = false,
            paddingBlockSize = 0
        )
        
        val unknownTypeData = byteArrayOf(
            0x99.toByte(), // Unknown type (not 0x00, 0x01, or 0x02)
            0x01, 0x02, 0x03 // Some data
        )
        
        // Should return the original data unchanged for unknown types
        val result = envelope.unwrap(unknownTypeData)
        assertTrue(unknownTypeData.contentEquals(result))
    }

    @Test
    fun testPayloadEnvelopeEmptyInput() {
        // Test unwrap with empty input (early return branch)
        val envelope = PayloadEnvelope(
            compressor = null,
            compressionMinBytes = 128,
            compressionEnabled = false
        )
        
        val result = envelope.unwrap(ByteArray(0))
        assertEquals(0, result.size)
    }

    // ── ByteArrayKey Coverage Tests ──────────────────────────────────────

    @Test
    fun testByteArrayKeyEqualsWrongType() {
        // Test equals with wrong type (not ByteArrayKey)
        val key = ByteArrayKey(byteArrayOf(1, 2, 3))
        
        assertFalse(key.equals("not a ByteArrayKey"))
        assertFalse(key.equals(42))
        assertFalse(key.equals(null))
        assertFalse(key.equals(byteArrayOf(1, 2, 3))) // Raw ByteArray, not ByteArrayKey
    }

    @Test
    fun testByteArrayKeyEqualsValidComparisons() {
        // Test valid equals comparisons
        val bytes1 = byteArrayOf(1, 2, 3)
        val bytes2 = byteArrayOf(1, 2, 3) // Same content, different array
        val bytes3 = byteArrayOf(4, 5, 6) // Different content
        
        val key1 = ByteArrayKey(bytes1)
        val key2 = ByteArrayKey(bytes2)
        val key3 = ByteArrayKey(bytes3)
        
        assertTrue(key1.equals(key1)) // Same reference
        assertTrue(key1.equals(key2)) // Same content
        assertFalse(key1.equals(key3)) // Different content
        
        // Test hashCode consistency
        assertEquals(key1.hashCode(), key2.hashCode())
        assertNotEquals(key1.hashCode(), key3.hashCode())
    }

    @Test
    fun testByteArrayKeyToString() {
        // Test toString method
        val bytes = byteArrayOf(0x01, 0x2A, 0xFF.toByte())
        val key = ByteArrayKey(bytes)
        val hexString = key.toString()
        
        assertEquals("012aff", hexString)
    }

    @Test
    fun testByteArrayExtensionToKey() {
        // Test the ByteArray.toKey() extension
        val bytes = byteArrayOf(1, 2, 3)
        val key = bytes.toKey()
        
        assertTrue(key is ByteArrayKey)
        assertTrue(bytes.contentEquals(key.bytes))
    }
}