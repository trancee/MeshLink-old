package io.meshlink.wire

import kotlin.test.*

/**
 * Coverage tests for wire protocol message classes.
 * Targets uncovered toString, equals, hashCode methods.
 */
class WireCoverageTest {

    @Test fun testTlvEntryEquality() {
        val value1 = byteArrayOf(1, 2, 3)
        val value2 = byteArrayOf(4, 5, 6)

        val entry1 = TlvEntry(0x80u, value1)
        val entry2 = TlvEntry(0x80u, value1)
        val entry3 = TlvEntry(0x81u, value1)
        val entry4 = TlvEntry(0x80u, value2)

        // equals edge cases
        assertFalse(entry1.equals(null))
        assertFalse(entry1.equals("not an entry"))
        assertTrue(entry1.equals(entry2))
        assertFalse(entry1.equals(entry3))
        assertFalse(entry1.equals(entry4))

        assertEquals(entry1.hashCode(), entry2.hashCode())
    }

    @Test fun testAdvertisementPayloadEquality() {
        val keyHash = ByteArray(12) { it.toByte() }

        val payload1 = AdvertisementPayload(1, 2, 3, keyHash, 0xFFu, 128)
        val payload2 = AdvertisementPayload(1, 2, 3, keyHash, 0xFFu, 128)
        val payload3 = AdvertisementPayload(2, 2, 3, keyHash, 0xFFu, 128)

        assertFalse(payload1.equals(null))
        assertFalse(payload1.equals("not a payload"))
        assertTrue(payload1.equals(payload2))
        assertFalse(payload1.equals(payload3))

        assertEquals(payload1.hashCode(), payload2.hashCode())
    }

    @Test fun testAdvertisementCodecInvalidKeyHash() {
        // Test encode with key hash that's too short
        assertFailsWith<IllegalArgumentException> {
            AdvertisementCodec.encode(1, 0, 0, ByteArray(11)) // < 12 bytes
        }
    }

    @Test fun testAdvertisementCodecInvalidPayloadSize() {
        // Test decode with payload that's too short
        assertFailsWith<IllegalArgumentException> {
            AdvertisementCodec.decode(ByteArray(15)) // < 16 bytes
        }
    }

    @Test fun testResumeRequestMessageCustomEquals() {
        val messageId = ByteArray(16) { it.toByte() }
        val msg1 = ResumeRequestMessage(messageId, 1000u)
        val msg2 = ResumeRequestMessage(messageId, 1000u)
        val msg3 = ResumeRequestMessage(messageId, 2000u)

        // Test custom equals implementation
        assertTrue(msg1 == msg2)
        assertFalse(msg1 == msg3)
        assertFalse(msg1.equals(null))
        assertFalse(msg1.equals("not a message"))

        // Test identity
        assertTrue(msg1 == msg1)

        assertEquals(msg1.hashCode(), msg2.hashCode())
    }

    @Test fun testTlvCodecEmptyExtensions() {
        // Empty extension list should encode to [0x00, 0x00]
        val encoded = TlvCodec.encode(emptyList())
        assertEquals(2, encoded.size)
        assertEquals(0, encoded[0])
        assertEquals(0, encoded[1])

        // Decoding empty should return empty list
        val (decoded, bytesConsumed) = TlvCodec.decode(encoded, 0)
        assertTrue(decoded.isEmpty())
        assertEquals(2, bytesConsumed)
    }

    @Test fun testTlvCodecTruncatedData() {
        // Test TLV decode error branches - truncated extension length
        assertFailsWith<IllegalArgumentException> {
            TlvCodec.decode(byteArrayOf(0x01), 0) // Only 1 byte, need 2 for length
        }
    }
}