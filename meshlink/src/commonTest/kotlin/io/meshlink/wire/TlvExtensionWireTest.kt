package io.meshlink.wire

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Tests that TLV extensions round-trip through wire codec encode/decode
 * for all 7 message types that support them.
 */
class TlvExtensionWireTest {

    private val sampleExtensions = listOf(
        TlvEntry(0x01u, byteArrayOf(0xAA.toByte(), 0xBB.toByte())),
        TlvEntry(0x80u, byteArrayOf(0xCC.toByte()))
    )

    private val peerId = ByteArray(12) { (it + 1).toByte() }
    private val messageId = ByteArray(16) { (it + 0x10).toByte() }

    // ── Keepalive ─────────────────────────────────────────────────

    @Test
    fun keepaliveWithExtensionsRoundTrips() {
        val encoded = ControlCodec.encodeKeepalive(12345uL, 0u, sampleExtensions)
        val decoded = ControlCodec.decodeKeepalive(encoded)
        assertEquals(12345uL, decoded.timestampMillis)
        assertEquals(2, decoded.extensions.size)
        assertEquals(0x01u.toUByte(), decoded.extensions[0].tag)
        assertContentEquals(byteArrayOf(0xAA.toByte(), 0xBB.toByte()), decoded.extensions[0].value)
        assertEquals(0x80u.toUByte(), decoded.extensions[1].tag)
        assertContentEquals(byteArrayOf(0xCC.toByte()), decoded.extensions[1].value)
    }

    @Test
    fun keepaliveWithoutExtensionsHasEmptyList() {
        val legacy = ByteArray(10) // old-format keepalive (no TLV trailer)
        legacy[0] = WireConstants.TYPE_KEEPALIVE
        val decoded = ControlCodec.decodeKeepalive(legacy)
        assertTrue(decoded.extensions.isEmpty())
    }

    // ── ChunkAck ──────────────────────────────────────────────────

    @Test
    fun chunkAckWithExtensionsRoundTrips() {
        val encoded = ChunkCodec.encodeChunkAck(messageId, 5u, 0uL, sampleExtensions)
        val decoded = ChunkCodec.decodeChunkAck(encoded)
        assertEquals(5u.toUShort(), decoded.ackSequence)
        assertEquals(2, decoded.extensions.size)
        assertEquals(0x01u.toUByte(), decoded.extensions[0].tag)
    }

    @Test
    fun chunkAckLegacyDecodeHasEmptyExtensions() {
        val legacy = ByteArray(35)
        legacy[0] = WireConstants.TYPE_CHUNK_ACK
        messageId.copyInto(legacy, 1)
        val decoded = ChunkCodec.decodeChunkAck(legacy)
        assertTrue(decoded.extensions.isEmpty())
    }

    // ── Nack ──────────────────────────────────────────────────────

    @Test
    fun nackWithExtensionsRoundTrips() {
        val encoded = ControlCodec.encodeNack(messageId, NackReason.BUFFER_FULL, sampleExtensions)
        val decoded = ControlCodec.decodeNack(encoded)
        assertEquals(NackReason.BUFFER_FULL, decoded.reason)
        assertEquals(2, decoded.extensions.size)
    }

    @Test
    fun nackLegacyDecodeHasEmptyExtensions() {
        val legacy = ByteArray(18)
        legacy[0] = WireConstants.TYPE_NACK
        messageId.copyInto(legacy, 1)
        val decoded = ControlCodec.decodeNack(legacy)
        assertTrue(decoded.extensions.isEmpty())
    }

    // ── ResumeRequest ─────────────────────────────────────────────

    @Test
    fun resumeRequestWithExtensionsRoundTrips() {
        val encoded = ControlCodec.encodeResumeRequest(messageId, 42u, sampleExtensions)
        val decoded = ControlCodec.decodeResumeRequest(encoded)
        assertEquals(42u, decoded.bytesReceived)
        assertEquals(2, decoded.extensions.size)
    }

    @Test
    fun deliveryAckWithExtensionsRoundTrips() {
        val encoded = MessagingCodec.encodeDeliveryAck(
            messageId, peerId, extensions = sampleExtensions
        )
        val decoded = MessagingCodec.decodeDeliveryAck(encoded)
        assertContentEquals(messageId, decoded.messageId)
        assertEquals(2, decoded.extensions.size)
    }

    @Test
    fun deliveryAckWithSignatureAndExtensionsRoundTrips() {
        val sig = ByteArray(64) { 0x55 }
        val pubKey = ByteArray(32) { 0x66 }
        val encoded = MessagingCodec.encodeDeliveryAck(
            messageId, peerId, sig, pubKey, sampleExtensions
        )
        val decoded = MessagingCodec.decodeDeliveryAck(encoded)
        assertContentEquals(sig, decoded.signature)
        assertContentEquals(pubKey, decoded.signerPublicKey)
        assertEquals(2, decoded.extensions.size)
    }

    @Test
    fun deliveryAckLegacyNoSigDecodeHasEmptyExtensions() {
        val legacy = ByteArray(30)
        legacy[0] = WireConstants.TYPE_DELIVERY_ACK
        messageId.copyInto(legacy, 1)
        val decoded = MessagingCodec.decodeDeliveryAck(legacy)
        assertTrue(decoded.extensions.isEmpty())
    }

    // ── Unknown tags are preserved ────────────────────────────────

    @Test
    fun unknownExtensionTagPreservedAcrossRoundTrip() {
        val unknownExt = listOf(TlvEntry(0xFEu, byteArrayOf(0x01, 0x02, 0x03)))
        val encoded = ControlCodec.encodeKeepalive(0uL, 0u, unknownExt)
        val decoded = ControlCodec.decodeKeepalive(encoded)
        assertEquals(1, decoded.extensions.size)
        assertEquals(0xFEu.toUByte(), decoded.extensions[0].tag)
        assertContentEquals(byteArrayOf(0x01, 0x02, 0x03), decoded.extensions[0].value)
    }

    // ── Empty extension value ─────────────────────────────────────

    @Test
    fun emptyExtensionValueRoundTrips() {
        val ext = listOf(TlvEntry(0x42u, ByteArray(0)))
        val encoded = ControlCodec.encodeNack(messageId, extensions = ext)
        val decoded = ControlCodec.decodeNack(encoded)
        assertEquals(1, decoded.extensions.size)
        assertEquals(0x42u.toUByte(), decoded.extensions[0].tag)
        assertEquals(0, decoded.extensions[0].value.size)
    }

    // ── Golden vector with extensions ─────────────────────────────

    @Test
    fun keepaliveGoldenVectorWithExtension() {
        // Keepalive: type(01) + flags(00) + timestamp(0000000000000000 LE)
        // + extLen(0500) + tag(01) + len(0200) + value(DEAD)
        val ext = listOf(TlvEntry(0x01u, byteArrayOf(0xDE.toByte(), 0xAD.toByte())))
        val encoded = ControlCodec.encodeKeepalive(0uL, 0u, ext)
        val expected = byteArrayOf(
            0x01, 0x00, // type + flags
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, // timestamp
            0x05, 0x00, // extensionLength = 5
            0x01, // tag
            0x02, 0x00, // value length = 2
            0xDE.toByte(), 0xAD.toByte() // value
        )
        assertContentEquals(expected, encoded)
    }
}
