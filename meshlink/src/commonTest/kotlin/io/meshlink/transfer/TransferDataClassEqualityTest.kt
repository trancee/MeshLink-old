package io.meshlink.transfer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * Verifies equals/hashCode on transfer result data classes that wrap
 * [ByteArray] fields.
 */
class TransferDataClassEqualityTest {

    private val msgId = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16)
    private val payload = byteArrayOf(0xDE.toByte(), 0xAD.toByte())

    // ── ChunkData ───────────────────────────────────────────────

    @Test
    fun chunkDataEqualWhenContentMatches() {
        val a = ChunkData(seqNum = 0, totalChunks = 5, payload = payload.copyOf())
        val b = ChunkData(seqNum = 0, totalChunks = 5, payload = payload.copyOf())
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun chunkDataNotEqualWhenPayloadDiffers() {
        val a = ChunkData(seqNum = 0, totalChunks = 5, payload = byteArrayOf(1))
        val b = ChunkData(seqNum = 0, totalChunks = 5, payload = byteArrayOf(2))
        assertNotEquals(a, b)
    }

    @Test
    fun chunkDataNotEqualWhenSeqNumDiffers() {
        val a = ChunkData(seqNum = 0, totalChunks = 5, payload = payload.copyOf())
        val b = ChunkData(seqNum = 1, totalChunks = 5, payload = payload.copyOf())
        assertNotEquals(a, b)
    }

    // ── TransferUpdate.Complete ──────────────────────────────────

    @Test
    fun completeEqualWhenAllFieldsMatch() {
        val a = TransferUpdate.Complete(msgId.copyOf(), ackedCount = 5, totalChunks = 5)
        val b = TransferUpdate.Complete(msgId.copyOf(), ackedCount = 5, totalChunks = 5)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun completeNotEqualWhenMessageIdDiffers() {
        val otherId = ByteArray(16) { 0xFF.toByte() }
        assertNotEquals(
            TransferUpdate.Complete(msgId, ackedCount = 5, totalChunks = 5),
            TransferUpdate.Complete(otherId, ackedCount = 5, totalChunks = 5)
        )
    }

    // ── ChunkAcceptResult.MessageComplete ────────────────────────

    @Test
    fun messageCompleteEqualWhenPayloadMatches() {
        val a = ChunkAcceptResult.MessageComplete(
            ackSeq = 4, sackBitmask = 0x1Fu, reassembledPayload = payload.copyOf()
        )
        val b = ChunkAcceptResult.MessageComplete(
            ackSeq = 4, sackBitmask = 0x1Fu, reassembledPayload = payload.copyOf()
        )
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun messageCompleteNotEqualWhenPayloadDiffers() {
        val a = ChunkAcceptResult.MessageComplete(
            ackSeq = 4, sackBitmask = 0x1Fu, reassembledPayload = byteArrayOf(1)
        )
        val b = ChunkAcceptResult.MessageComplete(
            ackSeq = 4, sackBitmask = 0x1Fu, reassembledPayload = byteArrayOf(2)
        )
        assertNotEquals(a, b)
    }

    // ── OutboundInfo ────────────────────────────────────────────

    @Test
    fun outboundInfoEqualWhenAllFieldsMatch() {
        val a = OutboundInfo(msgId.copyOf(), isComplete = true, isFailed = false)
        val b = OutboundInfo(msgId.copyOf(), isComplete = true, isFailed = false)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun outboundInfoNotEqualWhenMessageIdDiffers() {
        val otherId = ByteArray(16) { 0xFF.toByte() }
        assertNotEquals(
            OutboundInfo(msgId, isComplete = true, isFailed = false),
            OutboundInfo(otherId, isComplete = true, isFailed = false)
        )
    }

    // ── OutboundHandle ──────────────────────────────────────────

    @Test
    fun outboundHandleEqualWhenAllFieldsMatch() {
        val chunk = ChunkData(seqNum = 0, totalChunks = 1, payload = payload.copyOf())
        val a = OutboundHandle(msgId.copyOf(), chunks = listOf(chunk), totalChunks = 1)
        val chunkB = ChunkData(seqNum = 0, totalChunks = 1, payload = payload.copyOf())
        val b = OutboundHandle(msgId.copyOf(), chunks = listOf(chunkB), totalChunks = 1)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }
}
