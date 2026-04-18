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
}