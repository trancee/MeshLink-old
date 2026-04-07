package io.meshlink.wire

import io.meshlink.util.toBytes
import io.meshlink.util.toHex
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * Golden byte-level test vectors for the MeshLink wire format.
 *
 * Each test constructs a message with KNOWN fixed values, encodes it,
 * asserts the EXACT byte sequence (golden vector), then decodes the
 * golden vector and asserts all field values match.
 *
 * These vectors ensure binary compatibility across implementations.
 * All multi-byte integers are little-endian.
 */
class WireFormatGoldenVectorsTest {

    // Shared: messageId = 0x01..0x10 (16 bytes)
    private val messageId = ByteArray(16) { (it + 1).toByte() }

    // ────────────────────────────────────────────────────────────────────
    // Chunk (0x05) — first chunk (seq=0, includes totalChunks)
    //   messageId  = 0x01..0x10
    //   seqNumber  = 0x0000  (LE: 00 00)
    //   totalChunks = 0x000A (LE: 0a 00)  [only present when seq=0]
    //   payload    = "Hello"
    //
    // Golden hex:
    //   050102030405060708090a0b0c00000a0048656c6c6f
    // ────────────────────────────────────────────────────────────────────

    private val chunkGoldenHex =
        "05" +                                  // type: chunk
        "0102030405060708090a0b0c0d0e0f10" +    // messageId
        "0000" +                                // sequenceNumber = 0 (LE)
        "0a00" +                                // totalChunks = 10 (LE) — present because seq=0
        "48656c6c6f"                             // payload "Hello"

    @Test
    fun chunkGoldenVectorEncodes() {
        val encoded = WireCodec.encodeChunk(
            messageId = messageId,
            sequenceNumber = 0x0000u,
            totalChunks = 0x000Au,
            payload = "Hello".encodeToByteArray(),
        )
        assertEquals(chunkGoldenHex, encoded.toHex())
    }

    @Test
    fun chunkGoldenVectorDecodes() {
        val decoded = WireCodec.decodeChunk(chunkGoldenHex.toBytes())

        assertContentEquals(messageId, decoded.messageId)
        assertEquals(0u.toUShort(), decoded.sequenceNumber)
        assertEquals(10u.toUShort(), decoded.totalChunks)
        assertContentEquals("Hello".encodeToByteArray(), decoded.payload)
    }

    // ────────────────────────────────────────────────────────────────────
    // Chunk (0x05) — subsequent chunk (seq>0, no totalChunks)
    //   messageId  = 0x01..0x10
    //   seqNumber  = 0x0005  (LE: 05 00)
    //   payload    = "World"
    //
    // Golden hex:
    //   050102030405060708090a0b0c0500576f726c64
    // ────────────────────────────────────────────────────────────────────

    private val chunkSubsequentGoldenHex =
        "05" +                                  // type: chunk
        "0102030405060708090a0b0c0d0e0f10" +    // messageId
        "0500" +                                // sequenceNumber = 5 (LE)
        "576f726c64"                             // payload "World"

    @Test
    fun chunkSubsequentGoldenVectorEncodes() {
        val encoded = WireCodec.encodeChunk(
            messageId = messageId,
            sequenceNumber = 0x0005u,
            totalChunks = 0x000Au,
            payload = "World".encodeToByteArray(),
        )
        assertEquals(chunkSubsequentGoldenHex, encoded.toHex())
    }

    @Test
    fun chunkSubsequentGoldenVectorDecodes() {
        val decoded = WireCodec.decodeChunk(chunkSubsequentGoldenHex.toBytes())

        assertContentEquals(messageId, decoded.messageId)
        assertEquals(5u.toUShort(), decoded.sequenceNumber)
        assertEquals(null, decoded.totalChunks)
        assertContentEquals("World".encodeToByteArray(), decoded.payload)
    }

    // ────────────────────────────────────────────────────────────────────
    // ChunkAck (0x06)
    //   messageId       = 0x01..0x10
    //   ackSequence     = 0x0003  (LE: 03 00)
    //   sackBitmask     = 0xFF00FF00FF00FF00  (LE: 00 ff 00 ff 00 ff 00 ff)
    //
    // Layout: type(1) + msgId(16) + ackSeq(2 LE) + sackBitmask(8 LE)
    //
    // Golden hex:
    //   06010203040506070809..0300...00ff00ff00ff00ff0000
    // ────────────────────────────────────────────────────────────────────

    private val chunkAckGoldenHex =
        "06" +                                  // type: chunk_ack
        "0102030405060708090a0b0c0d0e0f10" +    // messageId
        "0300" +                                // ackSequence = 3 (LE)
        "00ff00ff00ff00ff" +                     // sackBitmask = 0xFF00FF00FF00FF00 (LE)
        "0000"                                  // empty TLV extensions

    @Test
    fun chunkAckGoldenVectorEncodes() {
        val encoded = WireCodec.encodeChunkAck(
            messageId = messageId,
            ackSequence = 0x0003u,
            sackBitmask = 0xFF00FF00FF00FF00uL,
        )
        assertEquals(chunkAckGoldenHex, encoded.toHex())
    }

    @Test
    fun chunkAckGoldenVectorDecodes() {
        val decoded = WireCodec.decodeChunkAck(chunkAckGoldenHex.toBytes())

        assertContentEquals(messageId, decoded.messageId)
        assertEquals(3u.toUShort(), decoded.ackSequence)
        assertEquals(0xFF00FF00FF00FF00uL, decoded.sackBitmask)
    }

    // ────────────────────────────────────────────────────────────────────
    // RoutedMessage (0x0a)
    //   messageId    = 0x01..0x0C
    //   origin       = 0x11 × 12
    //   destination   = 0xAA × 12
    //   hopLimit     = 5
    //   replayCounter = 0
    //   visitedList  = [] (empty)
    //   payload      = "routed data"
    //
    // Layout: type(1) + msgId(16) + origin(12) + dest(12) + hop(1)
    //         + replay(8 LE) + visitedCount(1) + payload(11) = 50 bytes
    //
    // Golden hex:
    //   0a0102030405060708090a0b0c
    //   1111111111111111
    //   aaaaaaaaaaaaaaaa
    //   05 0000000000000000 00
    //   726f757465642064617461
    // ────────────────────────────────────────────────────────────────────

    private val routedMessageGoldenHex =
        "0a" +                                  // type: routed_message
        "0102030405060708090a0b0c0d0e0f10" +    // messageId
        "111111111111111111111111" +                    // origin (12 × 0x11)
        "aaaaaaaaaaaaaaaaaaaaaaaa" +                    // destination (12 × 0xAA)
        "05" +                                  // hopLimit = 5
        "0000000000000000" +                    // replayCounter = 0 (LE)
        "00" +                                  // visitedCount = 0
        "00" +                                  // priority = 0 (normal)
        "726f757465642064617461"                 // payload "routed data"

    @Test
    fun routedMessageGoldenVectorEncodes() {
        val encoded = WireCodec.encodeRoutedMessage(
            messageId = messageId,
            origin = ByteArray(12) { 0x11 },
            destination = ByteArray(12) { 0xAA.toByte() },
            hopLimit = 5u,
            visitedList = emptyList(),
            payload = "routed data".encodeToByteArray(),
        )
        assertEquals(routedMessageGoldenHex, encoded.toHex())
        assertEquals(63, encoded.size)
    }

    @Test
    fun routedMessageGoldenVectorDecodes() {
        val decoded = WireCodec.decodeRoutedMessage(routedMessageGoldenHex.toBytes())

        assertContentEquals(messageId, decoded.messageId)
        assertContentEquals(ByteArray(12) { 0x11 }, decoded.origin)
        assertContentEquals(ByteArray(12) { 0xAA.toByte() }, decoded.destination)
        assertEquals(5u.toUByte(), decoded.hopLimit)
        assertEquals(0uL, decoded.replayCounter)
        assertEquals(0, decoded.visitedList.size)
        assertContentEquals("routed data".encodeToByteArray(), decoded.payload)
    }

    // ────────────────────────────────────────────────────────────────────
    // RoutedMessage with visited list (0x0a)
    //   Same base fields, but with replayCounter = 0x0000000100000002
    //   and visitedList = [0xEE × 8]
    //
    // replayCounter LE: 02 00 00 00 01 00 00 00
    // ────────────────────────────────────────────────────────────────────

    private val routedWithVisitedGoldenHex =
        "0a" +                                  // type
        "0102030405060708090a0b0c0d0e0f10" +    // messageId
        "111111111111111111111111" +                    // origin
        "aaaaaaaaaaaaaaaaaaaaaaaa" +                    // destination
        "05" +                                  // hopLimit = 5
        "0200000001000000" +                    // replayCounter = 0x0000000100000002 (LE)
        "01" +                                  // visitedCount = 1
        "eeeeeeeeeeeeeeeeeeeeeeee" +                    // visited[0] (12 × 0xEE)
        "00" +                                  // priority = 0 (normal)
        "726f757465642064617461"                 // payload "routed data"

    @Test
    fun routedMessageWithVisitedListGoldenVectorEncodes() {
        val encoded = WireCodec.encodeRoutedMessage(
            messageId = messageId,
            origin = ByteArray(12) { 0x11 },
            destination = ByteArray(12) { 0xAA.toByte() },
            hopLimit = 5u,
            visitedList = listOf(ByteArray(12) { 0xEE.toByte() }),
            payload = "routed data".encodeToByteArray(),
            replayCounter = 0x0000000100000002uL,
        )
        assertEquals(routedWithVisitedGoldenHex, encoded.toHex())
        assertEquals(75, encoded.size) // 62 + 12 visited entry
    }

    @Test
    fun routedMessageWithVisitedListGoldenVectorDecodes() {
        val decoded = WireCodec.decodeRoutedMessage(routedWithVisitedGoldenHex.toBytes())

        assertContentEquals(messageId, decoded.messageId)
        assertEquals(5u.toUByte(), decoded.hopLimit)
        assertEquals(0x0000000100000002uL, decoded.replayCounter)
        assertEquals(1, decoded.visitedList.size)
        assertContentEquals(ByteArray(12) { 0xEE.toByte() }, decoded.visitedList[0])
        assertContentEquals("routed data".encodeToByteArray(), decoded.payload)
    }

    // ────────────────────────────────────────────────────────────────────
    // Broadcast (0x09)
    //   messageId     = 0x01..0x0C
    //   origin        = 0xBB × 12
    //   remainingHops = 3
    //   appIdHash     = 0xCC × 8
    //   signature     = (none, sigLen = 0)
    //   payload       = "broadcast msg"
    //
    // Layout: type(1) + msgId(16) + origin(12) + hops(1) + appIdHash(8)
    //         + sigLen(1) + payload(13) = 44 bytes
    //
    // Golden hex:
    //   090102030405060708090a0b0c
    //   bbbbbbbbbbbbbbbb
    //   03
    //   cccccccccccccccc
    //   00
    //   62726f616463617374206d7367
    // ────────────────────────────────────────────────────────────────────

    private val broadcastGoldenHex =
        "09" +                                  // type: broadcast
        "0102030405060708090a0b0c0d0e0f10" +    // messageId
        "bbbbbbbbbbbbbbbbbbbbbbbb" +                    // origin (12 × 0xBB)
        "03" +                                  // remainingHops = 3
        "cccccccccccccccc" +                        // appIdHash (8 × 0xCC)
        "00" +                                  // flags = 0 (unsigned)
        "00" +                                  // priority = 0 (normal)
        "62726f616463617374206d7367"             // payload "broadcast msg"

    @Test
    fun broadcastGoldenVectorEncodes() {
        val encoded = WireCodec.encodeBroadcast(
            messageId = messageId,
            origin = ByteArray(12) { 0xBB.toByte() },
            remainingHops = 3u,
            appIdHash = ByteArray(8) { 0xCC.toByte() },
            payload = "broadcast msg".encodeToByteArray(),
        )
        assertEquals(broadcastGoldenHex, encoded.toHex())
        assertEquals(53, encoded.size)
    }

    @Test
    fun broadcastGoldenVectorDecodes() {
        val decoded = WireCodec.decodeBroadcast(broadcastGoldenHex.toBytes())

        assertContentEquals(messageId, decoded.messageId)
        assertContentEquals(ByteArray(12) { 0xBB.toByte() }, decoded.origin)
        assertEquals(3u.toUByte(), decoded.remainingHops)
        assertContentEquals(ByteArray(8) { 0xCC.toByte() }, decoded.appIdHash)
        assertEquals(0, decoded.signature.size)
        assertEquals(0, decoded.signerPublicKey.size)
        assertContentEquals("broadcast msg".encodeToByteArray(), decoded.payload)
    }

    // ────────────────────────────────────────────────────────────────────
    // DeliveryAck (0x0b)
    //   messageId   = 0x01..0x0C
    //   recipientId = 0xDD × 12
    //   signature   = (none, sigLen = 0)
    //
    // Layout: type(1) + msgId(16) + recipientId(12) + sigLen(1) = 30 bytes
    //
    // Golden hex:
    //   0b0102030405060708090a0b0c
    //   dddddddddddddddd
    //   00
    // ────────────────────────────────────────────────────────────────────

    private val deliveryAckGoldenHex =
        "0b" +                                  // type: delivery_ack
        "0102030405060708090a0b0c0d0e0f10" +    // messageId
        "dddddddddddddddddddddddd" +                   // recipientId (12 × 0xDD)
        "00" +                                  // sigLen = 0 (unsigned)
        "0000"                                  // empty TLV extensions

    @Test
    fun deliveryAckGoldenVectorEncodes() {
        val encoded = WireCodec.encodeDeliveryAck(
            messageId = messageId,
            recipientId = ByteArray(12) { 0xDD.toByte() },
        )
        assertEquals(deliveryAckGoldenHex, encoded.toHex())
        assertEquals(32, encoded.size)
    }

    @Test
    fun deliveryAckGoldenVectorDecodes() {
        val decoded = WireCodec.decodeDeliveryAck(deliveryAckGoldenHex.toBytes())

        assertContentEquals(messageId, decoded.messageId)
        assertContentEquals(ByteArray(12) { 0xDD.toByte() }, decoded.recipientId)
        assertEquals(0, decoded.signature.size)
        assertEquals(0, decoded.signerPublicKey.size)
    }

    // ────────────────────────────────────────────────────────────────────
    // ResumeRequest (0x08)
    //   messageId     = 0x01..0x0C
    //   bytesReceived = 0x12345678  (LE: 78 56 34 12)
    //
    // Layout: type(1) + msgId(16) + bytesReceived(4 LE) = 17 bytes
    //
    // Golden hex:
    //   080102030405060708090a0b0c78563412
    // ────────────────────────────────────────────────────────────────────

    private val resumeRequestGoldenHex =
        "08" +                                  // type: resume_request
        "0102030405060708090a0b0c0d0e0f10" +    // messageId
        "78563412" +                            // bytesReceived = 0x12345678 (LE)
        "0000"                                  // empty TLV extensions

    @Test
    fun resumeRequestGoldenVectorEncodes() {
        val encoded = WireCodec.encodeResumeRequest(
            messageId = messageId,
            bytesReceived = 0x12345678u,
        )
        assertEquals(resumeRequestGoldenHex, encoded.toHex())
        assertEquals(23, encoded.size)
    }

    @Test
    fun resumeRequestGoldenVectorDecodes() {
        val decoded = WireCodec.decodeResumeRequest(resumeRequestGoldenHex.toBytes())

        assertContentEquals(messageId, decoded.messageId)
        assertEquals(0x12345678u, decoded.bytesReceived)
    }

    // ────────────────────────────────────────────────────────────────────
    // Keepalive (0x01)
    //   flags          = 0x00
    //   timestampMillis = 0  (LE ULong)
    //
    //   01 00 0000000000000000
    // ────────────────────────────────────────────────────────────────────

    private val keepaliveZeroGoldenHex =
        "01" +                  // type
        "00" +                  // flags
        "0000000000000000" +    // timestampMillis = 0 (LE ULong)
        "0000"                  // empty TLV extensions

    // Non-zero: timestampMillis = 1_700_000_000_000  (0x18BCFE56800)
    //   LE bytes: 00 68 e5 cf 8b 01 00 00
    //
    //   01 00 0068e5cf8b010000
    private val keepaliveNonZeroGoldenHex =
        "01" +                  // type
        "00" +                  // flags
        "0068e5cf8b010000" +    // timestampMillis = 1_700_000_000_000 (LE ULong)
        "0000"                  // empty TLV extensions

    @Test
    fun keepaliveZeroGoldenVectorEncodes() {
        val encoded = WireCodec.encodeKeepalive(timestampMillis = 0uL)
        assertEquals(keepaliveZeroGoldenHex, encoded.toHex())
        assertEquals(12, encoded.size)
    }

    @Test
    fun keepaliveZeroGoldenVectorDecodes() {
        val decoded = WireCodec.decodeKeepalive(keepaliveZeroGoldenHex.toBytes())
        assertEquals(0u.toUByte(), decoded.flags)
        assertEquals(0uL, decoded.timestampMillis)
    }

    @Test
    fun keepaliveNonZeroGoldenVectorEncodes() {
        val encoded = WireCodec.encodeKeepalive(timestampMillis = 1_700_000_000_000uL)
        assertEquals(keepaliveNonZeroGoldenHex, encoded.toHex())
        assertEquals(12, encoded.size)
    }

    @Test
    fun keepaliveNonZeroGoldenVectorDecodes() {
        val decoded = WireCodec.decodeKeepalive(keepaliveNonZeroGoldenHex.toBytes())
        assertEquals(0u.toUByte(), decoded.flags)
        assertEquals(1_700_000_000_000uL, decoded.timestampMillis)
    }
    // for every message type with the golden input values.
    // ────────────────────────────────────────────────────────────────────

    @Test
    fun allGoldenVectorsRoundTrip() {
        // Chunk
        val chunkBytes = chunkGoldenHex.toBytes()
        val reEncoded = WireCodec.encodeChunk(
            messageId = WireCodec.decodeChunk(chunkBytes).messageId,
            sequenceNumber = WireCodec.decodeChunk(chunkBytes).sequenceNumber,
            totalChunks = WireCodec.decodeChunk(chunkBytes).totalChunks!!,
            payload = WireCodec.decodeChunk(chunkBytes).payload,
        )
        assertEquals(chunkGoldenHex, reEncoded.toHex(), "Chunk round-trip mismatch")

        // ChunkAck
        val ackBytes = chunkAckGoldenHex.toBytes()
        val ack = WireCodec.decodeChunkAck(ackBytes)
        val reAck = WireCodec.encodeChunkAck(ack.messageId, ack.ackSequence, ack.sackBitmask)
        assertEquals(chunkAckGoldenHex, reAck.toHex(), "ChunkAck round-trip mismatch")

        // Broadcast
        val bcast = WireCodec.decodeBroadcast(broadcastGoldenHex.toBytes())
        val reBcast = WireCodec.encodeBroadcast(
            bcast.messageId, bcast.origin, bcast.remainingHops,
            bcast.appIdHash, bcast.payload, bcast.signature, bcast.signerPublicKey,
        )
        assertEquals(broadcastGoldenHex, reBcast.toHex(), "Broadcast round-trip mismatch")

        // DeliveryAck
        val dack = WireCodec.decodeDeliveryAck(deliveryAckGoldenHex.toBytes())
        val reDack = WireCodec.encodeDeliveryAck(
            dack.messageId, dack.recipientId, dack.signature, dack.signerPublicKey,
        )
        assertEquals(deliveryAckGoldenHex, reDack.toHex(), "DeliveryAck round-trip mismatch")

        // ResumeRequest
        val rr = WireCodec.decodeResumeRequest(resumeRequestGoldenHex.toBytes())
        val reRr = WireCodec.encodeResumeRequest(rr.messageId, rr.bytesReceived)
        assertEquals(resumeRequestGoldenHex, reRr.toHex(), "ResumeRequest round-trip mismatch")

        // Keepalive
        val ka = WireCodec.decodeKeepalive(keepaliveNonZeroGoldenHex.toBytes())
        val reKa = WireCodec.encodeKeepalive(ka.timestampMillis, ka.flags)
        assertEquals(keepaliveNonZeroGoldenHex, reKa.toHex(), "Keepalive round-trip mismatch")
    }
}
