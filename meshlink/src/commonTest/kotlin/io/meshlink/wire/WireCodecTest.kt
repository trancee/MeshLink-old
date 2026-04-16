package io.meshlink.wire

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WireCodecTest {

    private val testMessageId = ByteArray(16) { it.toByte() } // 0x00..0x0F

    @Test
    fun chunkMessageEncodesToGoldenBytes() {
        // First chunk (seq=0): includes totalChunks field
        val encoded = ChunkCodec.encodeChunk(
            messageId = testMessageId,
            sequenceNumber = 0u,
            totalChunks = 3u,
            payload = "hello".encodeToByteArray()
        )

        // type(1) + messageId(12) + seqNum(2 LE) + totalChunks(2 LE) + payload(5)
        val expected = byteArrayOf(
            0x05,                                                           // type: chunk
            0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07,               // messageId[0..7]
            0x08, 0x09, 0x0A, 0x0B,                                        // messageId[8..11]
            0x0C, 0x0D, 0x0E, 0x0F,                                        // messageId[12..15]
            0x00, 0x00,                                                     // seqNum = 0 (LE)
            0x03, 0x00,                                                     // totalChunks = 3 (LE)
            0x68, 0x65, 0x6C, 0x6C, 0x6F                                   // "hello"
        )

        assertContentEquals(expected, encoded)
    }

    @Test
    fun chunkSubsequentEncodesWithoutTotalChunks() {
        // Subsequent chunk (seq>0): omits totalChunks field
        val encoded = ChunkCodec.encodeChunk(
            messageId = testMessageId,
            sequenceNumber = 1u,
            totalChunks = 3u,
            payload = "hello".encodeToByteArray()
        )

        // type(1) + messageId(12) + seqNum(2 LE) + payload(5) = 20 bytes (no totalChunks)
        val expected = byteArrayOf(
            0x05,                                                           // type: chunk
            0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07,               // messageId[0..7]
            0x08, 0x09, 0x0A, 0x0B,                                        // messageId[8..11]
            0x0C, 0x0D, 0x0E, 0x0F,                                        // messageId[12..15]
            0x01, 0x00,                                                     // seqNum = 1 (LE)
            0x68, 0x65, 0x6C, 0x6C, 0x6F                                   // "hello"
        )

        assertContentEquals(expected, encoded)
    }

    @Test
    fun chunkMessageDecodesFromGoldenBytes() {
        // First chunk (seq=0): totalChunks present
        val bytes = byteArrayOf(
            0x05,
            0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07,
            0x08, 0x09, 0x0A, 0x0B,
            0x0C, 0x0D, 0x0E, 0x0F,
            0x00, 0x00,
            0x03, 0x00,
            0x68, 0x65, 0x6C, 0x6C, 0x6F
        )

        val decoded = ChunkCodec.decodeChunk(bytes)

        assertContentEquals(testMessageId, decoded.messageId)
        assertEquals(0u.toUShort(), decoded.sequenceNumber)
        assertEquals(3u.toUShort(), decoded.totalChunks)
        assertContentEquals("hello".encodeToByteArray(), decoded.payload)
    }

    @Test
    fun chunkSubsequentDecodesWithoutTotalChunks() {
        // Subsequent chunk (seq>0): no totalChunks field
        val bytes = byteArrayOf(
            0x05,
            0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07,
            0x08, 0x09, 0x0A, 0x0B,
            0x0C, 0x0D, 0x0E, 0x0F,
            0x01, 0x00,
            0x68, 0x65, 0x6C, 0x6C, 0x6F
        )

        val decoded = ChunkCodec.decodeChunk(bytes)

        assertContentEquals(testMessageId, decoded.messageId)
        assertEquals(1u.toUShort(), decoded.sequenceNumber)
        assertEquals(null, decoded.totalChunks)
        assertContentEquals("hello".encodeToByteArray(), decoded.payload)
    }

    @Test
    fun chunkAckEncodesToGoldenBytes() {
        val encoded = ChunkCodec.encodeChunkAck(
            messageId = testMessageId,
            ackSequence = 5u,
            sackBitmask = 0x1Fu,
        )

        val expected = byteArrayOf(
            0x06,                                                           // type: chunk_ack
            0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07,               // messageId[0..7]
            0x08, 0x09, 0x0A, 0x0B,                                        // messageId[8..11]
            0x0C, 0x0D, 0x0E, 0x0F,                                        // messageId[12..15]
            0x05, 0x00,                                                     // ackSeq = 5 (LE)
            0x1F, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,                // sackBitmask = 0x1F (LE)
            0x00, 0x00                                                      // empty TLV extensions
        )

        assertContentEquals(expected, encoded)
    }

    @Test
    fun chunkAckDecodesFromGoldenBytes() {
        val bytes = byteArrayOf(
            0x06,
            0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07,
            0x08, 0x09, 0x0A, 0x0B,
            0x0C, 0x0D, 0x0E, 0x0F,
            0x05, 0x00,
            0x1F, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00
        )

        val decoded = ChunkCodec.decodeChunkAck(bytes)

        assertContentEquals(testMessageId, decoded.messageId)
        assertEquals(5u.toUShort(), decoded.ackSequence)
        assertEquals(0x1Fu.toULong(), decoded.sackBitmask)
    }

    @Test
    fun chunkEncodeDecodeRoundTrips() {
        // First chunk (seq=0): totalChunks preserved
        val payload = ByteArray(200) { (it % 256).toByte() }
        val encodedFirst = ChunkCodec.encodeChunk(testMessageId, 0u, 100u, payload)
        val decodedFirst = ChunkCodec.decodeChunk(encodedFirst)

        assertContentEquals(testMessageId, decodedFirst.messageId)
        assertEquals(0u.toUShort(), decodedFirst.sequenceNumber)
        assertEquals(100u.toUShort(), decodedFirst.totalChunks)
        assertContentEquals(payload, decodedFirst.payload)

        // Subsequent chunk (seq>0): totalChunks is null
        val encodedSubseq = ChunkCodec.encodeChunk(testMessageId, 42u, 100u, payload)
        val decodedSubseq = ChunkCodec.decodeChunk(encodedSubseq)

        assertContentEquals(testMessageId, decodedSubseq.messageId)
        assertEquals(42u.toUShort(), decodedSubseq.sequenceNumber)
        assertEquals(null, decodedSubseq.totalChunks)
        assertContentEquals(payload, decodedSubseq.payload)
    }

    @Test
    fun chunkAckEncodeDecodeRoundTrips() {
        val encoded = ChunkCodec.encodeChunkAck(testMessageId, 1000u, ULong.MAX_VALUE)
        val decoded = ChunkCodec.decodeChunkAck(encoded)

        assertContentEquals(testMessageId, decoded.messageId)
        assertEquals(1000u.toUShort(), decoded.ackSequence)
        assertEquals(ULong.MAX_VALUE, decoded.sackBitmask)
    }

    // --- Routed message (0x0a) ---

    private val originId = ByteArray(12) { (0xA0 + it).toByte() }
    private val destinationId = ByteArray(12) { (0xD0.toByte() + it).toByte() }

    @Test
    fun routedMessageEncodesWithVisitedListGoldenBytes() {
        val visitedHash = ByteArray(12) { (0xF0.toByte() + it).toByte() }
        val payload = "relay".encodeToByteArray()

        val encoded = MessagingCodec.encodeRoutedMessage(
            messageId = testMessageId,
            origin = originId,
            destination = destinationId,
            hopLimit = 5u,
            visitedList = listOf(visitedHash),
            payload = payload,
        )

        // type(1) + msgId(16) + origin(12) + dest(12) + hop(1) + replay(8) + vCount(1) + visited(12) + payload(5) = 68
        assertEquals(69, encoded.size)
        assertEquals(0x0a, encoded[0])  // type
        assertEquals(5.toByte(), encoded[41]) // hopLimit
        assertEquals(1.toByte(), encoded[50]) // visitedCount
    }

    @Test
    fun routedMessageRoundTrips() {
        val visited1 = ByteArray(12) { (0xF0.toByte() + it).toByte() }
        val visited2 = ByteArray(12) { (0xE0.toByte() + it).toByte() }
        val payload = ByteArray(100) { (it % 256).toByte() }

        val encoded = MessagingCodec.encodeRoutedMessage(
            messageId = testMessageId,
            origin = originId,
            destination = destinationId,
            hopLimit = 10u,
            visitedList = listOf(visited1, visited2),
            payload = payload,
        )

        val decoded = MessagingCodec.decodeRoutedMessage(encoded)

        assertContentEquals(testMessageId, decoded.messageId)
        assertContentEquals(originId, decoded.origin)
        assertContentEquals(destinationId, decoded.destination)
        assertEquals(10u.toUByte(), decoded.hopLimit)
        assertEquals(2, decoded.visitedList.size)
        assertContentEquals(visited1, decoded.visitedList[0])
        assertContentEquals(visited2, decoded.visitedList[1])
        assertContentEquals(payload, decoded.payload)
    }

    // --- Broadcast (0x09) ---

    @Test
    fun broadcastEncodeDecodeRoundTrips() {
        val payload = "hello mesh".encodeToByteArray()
        val appIdHash = ByteArray(8) { (0x10 + it).toByte() }

        val encoded = MessagingCodec.encodeBroadcast(
            messageId = testMessageId,
            origin = originId,
            remainingHops = 3u,
            appIdHash = appIdHash,
            payload = payload,
        )

        // type(1) + messageId(12) + origin(8) + remainingHops(1) + appIdHash(8) + sigLen(1) + payload
        assertEquals(1 + 16 + 12 + 1 + 8 + 1 + 1 + payload.size, encoded.size)
        assertEquals(WireConstants.TYPE_BROADCAST, encoded[0])

        val decoded = MessagingCodec.decodeBroadcast(encoded)

        assertContentEquals(testMessageId, decoded.messageId)
        assertContentEquals(originId, decoded.origin)
        assertEquals(3u.toUByte(), decoded.remainingHops)
        assertContentEquals(appIdHash, decoded.appIdHash)
        assertContentEquals(payload, decoded.payload)
    }

    // --- DeliveryAck (0x0b) ---

    @Test
    fun deliveryAckEncodeDecodeRoundTrips() {
        val encoded = MessagingCodec.encodeDeliveryAck(
            messageId = testMessageId,
            recipientId = destinationId,
        )

        // type(1) + messageId(16) + recipientId(12) + flags(1) + ext(2) = 32
        assertEquals(32, encoded.size)
        assertEquals(WireConstants.TYPE_DELIVERY_ACK, encoded[0])

        val decoded = MessagingCodec.decodeDeliveryAck(encoded)

        assertContentEquals(testMessageId, decoded.messageId)
        assertContentEquals(destinationId, decoded.recipientId)
    }

    // --- Batch 12 Cycle 1: Decode rejects truncated data ---

    @Test
    fun decodeChunkThrowsOnTruncatedData() {
        assertFailsWith<IllegalArgumentException> {
            ChunkCodec.decodeChunk(byteArrayOf(WireConstants.TYPE_CHUNK))
        }
        assertFailsWith<IllegalArgumentException> {
            ChunkCodec.decodeChunkAck(byteArrayOf(WireConstants.TYPE_CHUNK_ACK) + ByteArray(10))
        }
        assertFailsWith<IllegalArgumentException> {
            MessagingCodec.decodeBroadcast(byteArrayOf(WireConstants.TYPE_BROADCAST) + ByteArray(20))
        }
        assertFailsWith<IllegalArgumentException> {
            MessagingCodec.decodeDeliveryAck(byteArrayOf(WireConstants.TYPE_DELIVERY_ACK) + ByteArray(15))
        }
        assertFailsWith<IllegalArgumentException> {
            MessagingCodec.decodeRoutedMessage(byteArrayOf(WireConstants.TYPE_ROUTED_MESSAGE) + ByteArray(30))
        }
    }

    // --- Batch 12 Cycle 2: Decode rejects wrong type byte ---

    @Test
    fun decodeRejectsWrongTypeByte() {
        // Valid-length chunk data but with broadcast type byte
        val chunkData = ChunkCodec.encodeChunk(testMessageId, 0u, 1u, "x".encodeToByteArray())
        chunkData[0] = WireConstants.TYPE_BROADCAST // corrupt type
        assertFailsWith<IllegalArgumentException> {
            ChunkCodec.decodeChunk(chunkData)
        }

        // Valid-length broadcast with chunk type byte
        val broadcastData = MessagingCodec.encodeBroadcast(testMessageId, ByteArray(12), 3u, payload = "y".encodeToByteArray())
        broadcastData[0] = WireConstants.TYPE_CHUNK
        assertFailsWith<IllegalArgumentException> {
            MessagingCodec.decodeBroadcast(broadcastData)
        }
    }

    // --- Visited List Validation ---

    @Test
    fun decodeRoutedMessageRejectsTruncatedVisitedList() {
        // Build a routed message with visitedCount=5 but only enough data for 1 entry
        val header = ByteArray(51) // ROUTED_HEADER_SIZE = 51
        header[0] = WireConstants.TYPE_ROUTED_MESSAGE
        header[50] = 5 // visitedCount = 5 (claims 5×12=60 bytes of visited data)
        // Only provide 8 bytes of visited data (1 entry, not 5)
        val truncated = header + ByteArray(12) + "payload".encodeToByteArray()

        val ex = assertFailsWith<IllegalArgumentException> {
            MessagingCodec.decodeRoutedMessage(truncated)
        }
        assertTrue(ex.message!!.contains("truncated"), "Error should mention truncation: ${ex.message}")
    }

    @Test
    fun encodeRoutedMessageRejectsVisitedListOver255() {
        val oversized = (0..255).map { ByteArray(12) { it.toByte() } } // 256 entries
        assertFailsWith<IllegalArgumentException> {
            MessagingCodec.encodeRoutedMessage(
                messageId = testMessageId,
                origin = ByteArray(12),
                destination = ByteArray(12),
                hopLimit = 10u,
                visitedList = oversized,
                payload = "x".encodeToByteArray()
            )
        }
    }

    // --- Wire Protocol Hardening ---

    @Test
    fun decodeBroadcastRejectsTruncatedSignature() {
        // Craft broadcast with flags=0x01 (has signature) but only 10 bytes remaining
        val header = ByteArray(39) // BROADCAST_HEADER_SIZE = 39
        header[0] = WireConstants.TYPE_BROADCAST
        header[38] = 0x01 // FLAG_HAS_SIGNATURE, but no signature bytes follow
        val truncated = header + ByteArray(10) // only 10 bytes, need 64+32=96

        assertFailsWith<IllegalArgumentException> {
            MessagingCodec.decodeBroadcast(truncated)
        }
    }

    @Test
    fun decodeChunkRejectsSequenceExceedingTotal() {
        // Craft first chunk (seq=0) with totalChunks=0 (invalid: seq >= total)
        // We need to manually build the bytes since encodeChunk would create a valid first chunk
        val buf = byteArrayOf(
            0x05,                                                           // type: chunk
            0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07,               // messageId[0..7]
            0x08, 0x09, 0x0A, 0x0B,                                        // messageId[8..11]
            0x0C, 0x0D, 0x0E, 0x0F,                                        // messageId[12..15]
            0x00, 0x00,                                                     // seqNum = 0 (LE)
            0x00, 0x00,                                                     // totalChunks = 0 (LE) — invalid
            0x64, 0x61, 0x74, 0x61                                          // "data"
        )
        assertFailsWith<IllegalArgumentException> {
            ChunkCodec.decodeChunk(buf)
        }
    }

    @Test
    fun decodeDeliveryAckRejectsTruncatedSignature() {
        // Craft delivery ACK with flags=0x01 (has signature) but insufficient data
        val header = ByteArray(30) // DELIVERY_ACK_HEADER_SIZE = 30
        header[0] = WireConstants.TYPE_DELIVERY_ACK
        header[29] = 0x01 // FLAG_HAS_SIGNATURE, but no signature bytes follow
        val truncated = header + ByteArray(10) // only 10 bytes, need 64+32=96

        assertFailsWith<IllegalArgumentException> {
            MessagingCodec.decodeDeliveryAck(truncated)
        }
    }

    // --- Handshake (0x00) ---

    @Test
    fun handshakeEncodesToGoldenBytes() {
        val noisePayload = byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte())
        val encoded = ControlCodec.encodeHandshake(
            step = 0u,
            noiseMessage = noisePayload,
        )

        // type(1) + step(1) + noiseMessage(4) = 6
        val expected = byteArrayOf(
            0x00,                   // type: handshake
            0x00,                   // step = 0
            0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte()  // noise payload
        )

        assertContentEquals(expected, encoded)
    }

    @Test
    fun handshakeDecodesFromGoldenBytes() {
        val bytes = byteArrayOf(
            0x00,                   // type: handshake
            0x02,                   // step = 2
            0xDE.toByte(), 0xAD.toByte()  // noise payload
        )

        val decoded = ControlCodec.decodeHandshake(bytes)

        assertEquals(2u.toUByte(), decoded.step)
        assertContentEquals(byteArrayOf(0xDE.toByte(), 0xAD.toByte()), decoded.noiseMessage)
    }

    @Test
    fun handshakeRoundTrips() {
        val noiseMessage = ByteArray(128) { (it % 256).toByte() }
        val encoded = ControlCodec.encodeHandshake(step = 1u, noiseMessage = noiseMessage)
        val decoded = ControlCodec.decodeHandshake(encoded)

        assertEquals(1u.toUByte(), decoded.step)
        assertContentEquals(noiseMessage, decoded.noiseMessage)
    }

    @Test
    fun handshakeDecodeRejectsTruncated() {
        // Only type byte, no step
        assertFailsWith<IllegalArgumentException> {
            ControlCodec.decodeHandshake(byteArrayOf(0x00))
        }
    }

    @Test
    fun handshakeDecodeRejectsWrongType() {
        assertFailsWith<IllegalArgumentException> {
            ControlCodec.decodeHandshake(byteArrayOf(0x06, 0x00))
        }
    }

    @Test
    fun handshakeDecodeRejectsInvalidStep() {
        // step = 3 is invalid (only 0, 1, 2 are valid Noise XX steps)
        assertFailsWith<IllegalArgumentException> {
            ControlCodec.decodeHandshake(byteArrayOf(0x00, 0x03, 0xAA.toByte()))
        }
    }

    @Test
    fun handshakeWithEmptyNoiseMessage() {
        val encoded = ControlCodec.encodeHandshake(step = 0u, noiseMessage = ByteArray(0))
        val decoded = ControlCodec.decodeHandshake(encoded)

        assertEquals(0u.toUByte(), decoded.step)
        assertEquals(0, decoded.noiseMessage.size)
    }

    // --- ResumeRequest tests ---

    @Test
    fun resumeRequestEncodesToGoldenBytes() {
        val encoded = ControlCodec.encodeResumeRequest(
            messageId = testMessageId,
            bytesReceived = 0x04030201u,
        )

        // type(1) + messageId(12) + bytesReceived(4 LE) + ext(2) = 19
        val expected = byteArrayOf(
            0x08,                                                           // type: resume_request
            0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07,               // messageId[0..7]
            0x08, 0x09, 0x0A, 0x0B,                                        // messageId[8..11]
            0x0C, 0x0D, 0x0E, 0x0F,                                        // messageId[12..15]
            0x01, 0x02, 0x03, 0x04,                                         // bytesReceived = 0x04030201 (LE)
            0x00, 0x00                                                      // empty TLV extensions
        )

        assertContentEquals(expected, encoded)
    }

    @Test
    fun resumeRequestRoundTrip() {
        val messageId = ByteArray(16) { (0xA0 + it).toByte() }
        val bytesReceived = 123456u

        val encoded = ControlCodec.encodeResumeRequest(messageId, bytesReceived)
        val decoded = ControlCodec.decodeResumeRequest(encoded)

        assertContentEquals(messageId, decoded.messageId)
        assertEquals(bytesReceived, decoded.bytesReceived)
    }

    @Test
    fun resumeRequestRejectsTooShort() {
        val tooShort = ByteArray(16) { 0x08 }
        assertFailsWith<IllegalArgumentException> {
            ControlCodec.decodeResumeRequest(tooShort)
        }
    }

    @Test
    fun resumeRequestTypeByte() {
        val encoded = ControlCodec.encodeResumeRequest(
            messageId = testMessageId,
            bytesReceived = 0u,
        )
        assertEquals(0x08, encoded[0])
    }

    // --- Priority field ---

    @Test
    fun routedMessagePriorityRoundTrips() {
        for (priority in listOf<Byte>(-1, 0, 1)) {
            val encoded = MessagingCodec.encodeRoutedMessage(
                messageId = testMessageId,
                origin = originId,
                destination = destinationId,
                hopLimit = 5u,
                visitedList = emptyList(),
                payload = "data".encodeToByteArray(),
                priority = priority,
            )
            val decoded = MessagingCodec.decodeRoutedMessage(encoded)
            assertEquals(priority, decoded.priority, "Priority $priority should round-trip")
        }
    }

    @Test
    fun broadcastPriorityRoundTrips() {
        for (priority in listOf<Byte>(-1, 0, 1)) {
            val encoded = MessagingCodec.encodeBroadcast(
                messageId = testMessageId,
                origin = originId,
                remainingHops = 3u,
                payload = "test".encodeToByteArray(),
                priority = priority,
            )
            val decoded = MessagingCodec.decodeBroadcast(encoded)
            assertEquals(priority, decoded.priority, "Broadcast priority $priority should round-trip")
        }
    }

    @Test
    fun routedMessageDefaultPriorityIsNormal() {
        val encoded = MessagingCodec.encodeRoutedMessage(
            messageId = testMessageId,
            origin = originId,
            destination = destinationId,
            hopLimit = 5u,
            visitedList = emptyList(),
            payload = "data".encodeToByteArray(),
        )
        val decoded = MessagingCodec.decodeRoutedMessage(encoded)
        assertEquals(0, decoded.priority, "Default priority should be 0 (normal)")
    }

    // --- Babel Hello/Update ---

    @Test
    fun helloEncodeDecodeRoundTrips() {
        val sender = originId
        val encoded = RoutingCodec.encodeHello(sender, seqNo = 42u)
        assertEquals(WireConstants.TYPE_HELLO, encoded[0])

        val decoded = RoutingCodec.decodeHello(encoded)
        assertContentEquals(sender, decoded.sender)
        assertEquals(42u.toUShort(), decoded.seqNo)
    }

    @Test
    fun updateEncodeDecodeRoundTrips() {
        val dest = destinationId
        val pubKey = ByteArray(32) { (0xAA + it).toByte() }

        val encoded = RoutingCodec.encodeUpdate(
            destination = dest,
            metric = 150u,
            seqNo = 7u,
            publicKey = pubKey,
        )
        assertEquals(WireConstants.TYPE_UPDATE, encoded[0])
        assertEquals(49, encoded.size, "Update should be 49 bytes")

        val decoded = RoutingCodec.decodeUpdate(encoded)
        assertContentEquals(dest, decoded.destination)
        assertEquals(150u.toUShort(), decoded.metric)
        assertEquals(7u.toUShort(), decoded.seqNo)
        assertContentEquals(pubKey, decoded.publicKey)
    }

    @Test
    fun updateRejectsShortPublicKey() {
        assertFailsWith<IllegalArgumentException> {
            RoutingCodec.encodeUpdate(
                destination = destinationId,
                metric = 1u,
                seqNo = 1u,
                publicKey = ByteArray(16), // too short
            )
        }
    }
}
