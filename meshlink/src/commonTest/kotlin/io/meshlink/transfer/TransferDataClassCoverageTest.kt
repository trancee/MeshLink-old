package io.meshlink.transfer

import io.meshlink.util.ByteArrayKey
import kotlin.test.*

/**
 * Coverage tests for transfer-related data classes.
 * Targets uncovered equality edge cases in SackTracker.
 */
class TransferDataClassCoverageTest {

    // ── CutThroughBuffer Data Classes Coverage ──

    @Test fun testBufferedChunkEquality() {
        val data1 = byteArrayOf(1, 2, 3, 4)
        val data2 = byteArrayOf(5, 6, 7, 8)

        val chunk1 = CutThroughBuffer.BufferedChunk(0, data1, 1000L)
        val chunk2 = CutThroughBuffer.BufferedChunk(0, data1, 1000L)
        val chunk3 = CutThroughBuffer.BufferedChunk(1, data1, 1000L) // Different sequenceNumber
        val chunk4 = CutThroughBuffer.BufferedChunk(0, data2, 1000L) // Different data
        val chunk5 = CutThroughBuffer.BufferedChunk(0, data1, 2000L) // Different timestamp

        // Test data class equals
        assertEquals(chunk1, chunk2)
        assertNotEquals(chunk1, chunk3)
        assertNotEquals(chunk1, chunk4)
        assertNotEquals(chunk1, chunk5)
        assertNotEquals<Any?>(chunk1, null)
        assertNotEquals<Any?>(chunk1, "not a chunk")

        // Test hashCode consistency
        assertEquals(chunk1.hashCode(), chunk2.hashCode())
    }

    @Test fun testRelaySessionEquality() {
        val messageId1 = ByteArrayKey(byteArrayOf(1, 2, 3))
        val messageId2 = ByteArrayKey(byteArrayOf(4, 5, 6))
        val nextHop1 = byteArrayOf(10, 20, 30)
        val nextHop2 = byteArrayOf(40, 50, 60)

        val session1 = CutThroughBuffer.RelaySession(messageId1, 10, nextHop1)
        val session2 = CutThroughBuffer.RelaySession(messageId1, 10, nextHop1)
        val session3 = CutThroughBuffer.RelaySession(messageId2, 10, nextHop1) // Different messageId
        val session4 = CutThroughBuffer.RelaySession(messageId1, 11, nextHop1) // Different totalChunks
        val session5 = CutThroughBuffer.RelaySession(messageId1, 10, nextHop2) // Different nextHop

        assertEquals(session1, session2)
        assertNotEquals(session1, session3)
        assertNotEquals(session1, session4)
        assertNotEquals(session1, session5)
        assertNotEquals<Any?>(session1, null)
        assertNotEquals<Any?>(session1, "not a session")

        assertEquals(session1.hashCode(), session2.hashCode())
    }

    @Test fun testRelaySessionProperties() {
        val messageId = ByteArrayKey(byteArrayOf(1, 2, 3))
        val nextHop = byteArrayOf(10, 20, 30)
        val session = CutThroughBuffer.RelaySession(messageId, 3, nextHop)

        // Initially not complete
        assertFalse(session.isComplete)
        assertEquals(0, session.bufferBytes)

        // Add some chunks
        session.chunks[0] = CutThroughBuffer.BufferedChunk(0, byteArrayOf(1, 2, 3, 4, 5), 1000L)
        session.chunks[1] = CutThroughBuffer.BufferedChunk(1, byteArrayOf(6, 7), 1001L)
        session.forwardedCount = 2

        assertEquals(7, session.bufferBytes) // 5 + 2 bytes
        assertFalse(session.isComplete) // 2 < 3

        session.forwardedCount = 3
        assertTrue(session.isComplete) // 3 == 3
    }

    // ── SackTracker Coverage ──

    @Test fun testSackTrackerStatus() {
        val tracker = SackTracker(10)

        // Record some chunks: 0, 2, 4
        tracker.record(0)
        tracker.record(2)
        tracker.record(4)

        val status = tracker.status()

        // ackSeq should be 0 (highest contiguous from 0)
        assertEquals(0, status.ackSeq)

        // sackBitmask should have bits set for chunks 2, 4 relative to base=1
        // Bit 1 for chunk 2, bit 3 for chunk 4
        val expectedBitmask = (1uL shl 1) or (1uL shl 3)
        assertEquals(expectedBitmask, status.sackBitmask)

        assertFalse(tracker.isComplete())
    }

    @Test fun testSackTrackerStatusDataClass() {
        val status1 = SackTracker.Status(5, 0xABCDu)
        val status2 = SackTracker.Status(5, 0xABCDu)
        val status3 = SackTracker.Status(6, 0xABCDu)

        assertEquals(status1, status2)
        assertNotEquals(status1, status3)
        assertEquals(status1.hashCode(), status2.hashCode())
    }

    @Test fun testSackTrackerComplete() {
        val tracker = SackTracker(3)

        // Record all chunks
        tracker.record(0)
        tracker.record(1)
        tracker.record(2)

        assertTrue(tracker.isComplete())

        val status = tracker.status()
        assertEquals(2, status.ackSeq) // Highest contiguous is 2
        assertEquals(0uL, status.sackBitmask) // No gaps
    }

    @Test fun testSackTrackerMissingChunks() {
        // Test the companion object method
        val missing = SackTracker.missingChunks(
            totalChunks = 10,
            ackSeq = 2, // Chunks 0,1,2 are acked
            sackBitmask = (1uL shl 1) or (1uL shl 3) // Chunks 4,6 are acked (relative to base=3)
        )

        // Should be missing chunks 3, 5, 7, 8, 9 (base=3, so 0,2,4,5,6 are missing from base)
        val expected = listOf(3, 5, 7, 8, 9)
        assertEquals(expected, missing)
    }

    @Test fun testSackTrackerEdgeCases() {
        val tracker = SackTracker(5)

        // Record out-of-bounds chunk (should be ignored)
        tracker.record(-1)
        tracker.record(10)

        val status = tracker.status()
        assertEquals(-1, status.ackSeq) // No valid chunks recorded
        assertEquals(0uL, status.sackBitmask)
    }

    // ── Additional Transfer Data Classes Coverage ──

    @Test fun testOutboundInfoEquals() {
        val messageId1 = ByteArray(16) { 1 }
        val messageId2 = ByteArray(16) { 2 }

        val a = OutboundInfo(messageId1, isComplete = true, isFailed = false)
        val b = OutboundInfo(messageId1.copyOf(), isComplete = true, isFailed = false) // same values
        val c = OutboundInfo(messageId2, isComplete = true, isFailed = false) // different messageId
        val d = OutboundInfo(messageId1, isComplete = false, isFailed = false) // different isComplete
        val e = OutboundInfo(messageId1, isComplete = true, isFailed = true) // different isFailed

        // Test equals branches
        assertTrue(a == a) // same reference
        assertTrue(a == b) // same values
        assertFalse(a == c) // different messageId
        assertFalse(a == d) // different isComplete
        assertFalse(a == e) // different isFailed
        assertFalse(a.equals(null)) // null
        assertFalse(a.equals("string")) // different type

        // Test hashCode consistency
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test fun testOutboundHandleEquals() {
        val messageId1 = ByteArray(16) { 1 }
        val messageId2 = ByteArray(16) { 2 }
        val chunks1 = listOf(
            ChunkData(0, 3, byteArrayOf(1, 2, 3)),
            ChunkData(1, 3, byteArrayOf(4, 5, 6))
        )
        val chunks2 = listOf(
            ChunkData(0, 2, byteArrayOf(7, 8, 9))
        )

        val a = OutboundHandle(messageId1, chunks1, 3)
        val b = OutboundHandle(messageId1.copyOf(), chunks1, 3) // same values
        val c = OutboundHandle(messageId2, chunks1, 3) // different messageId
        val d = OutboundHandle(messageId1, chunks2, 3) // different chunks
        val e = OutboundHandle(messageId1, chunks1, 5) // different totalChunks

        // Test equals branches
        assertTrue(a == a) // same reference
        assertTrue(a == b) // same values
        assertFalse(a == c) // different messageId
        assertFalse(a == d) // different chunks
        assertFalse(a == e) // different totalChunks
        assertFalse(a.equals(null)) // null
        assertFalse(a.equals("string")) // different type

        // Test hashCode consistency
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test fun testChunkAcceptResultMessageCompleteEquals() {
        val payload1 = ByteArray(20) { 1 }
        val payload2 = ByteArray(20) { 2 }

        val a = ChunkAcceptResult.MessageComplete(ackSeq = 5, sackBitmask = 0xABCDu, reassembledPayload = payload1)
        val b = ChunkAcceptResult.MessageComplete(ackSeq = 5, sackBitmask = 0xABCDu, reassembledPayload = payload1.copyOf()) // same values
        val c = ChunkAcceptResult.MessageComplete(ackSeq = 6, sackBitmask = 0xABCDu, reassembledPayload = payload1) // different ackSeq
        val d = ChunkAcceptResult.MessageComplete(ackSeq = 5, sackBitmask = 0x1234u, reassembledPayload = payload1) // different sackBitmask
        val e = ChunkAcceptResult.MessageComplete(ackSeq = 5, sackBitmask = 0xABCDu, reassembledPayload = payload2) // different payload

        // Test equals branches
        assertTrue(a == a) // same reference
        assertTrue(a == b) // same values
        assertFalse(a == c) // different ackSeq
        assertFalse(a == d) // different sackBitmask
        assertFalse(a == e) // different reassembledPayload
        assertFalse(a.equals(null)) // null
        assertFalse(a.equals("string")) // different type

        // Test against other sealed variants
        val ack = ChunkAcceptResult.Ack(5, 0xABCDu)
        val rejected = ChunkAcceptResult.Rejected
        assertFalse(a.equals(ack))
        assertFalse(a.equals(rejected))

        // Test hashCode consistency
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test fun testChunkDataEquals() {
        val payload1 = ByteArray(10) { 1 }
        val payload2 = ByteArray(10) { 2 }

        val a = ChunkData(seqNum = 3, totalChunks = 10, payload = payload1)
        val b = ChunkData(seqNum = 3, totalChunks = 10, payload = payload1.copyOf()) // same values
        val c = ChunkData(seqNum = 4, totalChunks = 10, payload = payload1) // different seqNum
        val d = ChunkData(seqNum = 3, totalChunks = 11, payload = payload1) // different totalChunks
        val e = ChunkData(seqNum = 3, totalChunks = 10, payload = payload2) // different payload

        // Test equals branches
        assertTrue(a == a) // same reference
        assertTrue(a == b) // same values
        assertFalse(a == c) // different seqNum
        assertFalse(a == d) // different totalChunks
        assertFalse(a == e) // different payload
        assertFalse(a.equals(null)) // null
        assertFalse(a.equals("string")) // different type

        // Test hashCode consistency
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test fun testTransferUpdateCompleteEquals() {
        val messageId1 = ByteArray(16) { 1 }
        val messageId2 = ByteArray(16) { 2 }

        val a = TransferUpdate.Complete(messageId = messageId1, ackedCount = 5, totalChunks = 10)
        val b = TransferUpdate.Complete(messageId = messageId1.copyOf(), ackedCount = 5, totalChunks = 10) // same values
        val c = TransferUpdate.Complete(messageId = messageId2, ackedCount = 5, totalChunks = 10) // different messageId
        val d = TransferUpdate.Complete(messageId = messageId1, ackedCount = 6, totalChunks = 10) // different ackedCount
        val e = TransferUpdate.Complete(messageId = messageId1, ackedCount = 5, totalChunks = 11) // different totalChunks

        // Test equals branches
        assertTrue(a == a) // same reference
        assertTrue(a == b) // same values
        assertFalse(a == c) // different messageId
        assertFalse(a == d) // different ackedCount
        assertFalse(a == e) // different totalChunks
        assertFalse(a.equals(null)) // null
        assertFalse(a.equals("string")) // different type

        // Test against other sealed variants
        val progress = TransferUpdate.Progress(ackedCount = 5, totalChunks = 10, chunksToSend = emptyList())
        val unknown = TransferUpdate.Unknown
        assertFalse(a.equals(progress))
        assertFalse(a.equals(unknown))

        // Test hashCode consistency
        assertEquals(a.hashCode(), b.hashCode())
    }
}