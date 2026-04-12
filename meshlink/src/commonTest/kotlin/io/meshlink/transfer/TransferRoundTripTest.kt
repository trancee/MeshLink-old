package io.meshlink.transfer

import io.meshlink.util.ByteArrayKey
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Full round-trip boundary tests for the transfer subsystem.
 *
 * Each test simulates both sender and receiver sides using two
 * [TransferEngine] instances, verifying that chunked payloads
 * survive the send → chunk → receive → ACK → reassemble cycle
 * through the public interface only.
 */
class TransferRoundTripTest {

    private fun key(hex: String) = ByteArrayKey(hex.encodeToByteArray())
    private fun msgKey() = key("msg-${counter++}")
    private fun msgId() = ByteArray(16) { counter.toByte() }

    companion object {
        private var counter = 0
    }

    @Test
    fun singleChunkPayloadRoundTrips() {
        val sender = TransferEngine()
        val receiver = TransferEngine()
        val payload = "hello mesh".encodeToByteArray()
        val id = msgId()
        val k = key(id.joinToString(""))

        // Sender: chunk the payload
        val handle = sender.beginSend(k, id, payload, chunkSize = 100)
        assertNotNull(handle)
        assertEquals(1, handle.totalChunks)

        // Receiver: receive the single chunk
        val chunk = handle.chunks[0]
        val result = receiver.onChunkReceived(k, chunk.seqNum, chunk.totalChunks, chunk.payload)

        // Receiver gets complete reassembled payload
        assertIs<ChunkAcceptResult.MessageComplete>(result)
        assertContentEquals(payload, result.reassembledPayload)

        // Sender: process the ACK
        val update = sender.onAck(k, result.ackSeq, result.sackBitmask)
        assertIs<TransferUpdate.Complete>(update)
    }

    @Test
    fun multiChunkPayloadRoundTrips() {
        val sender = TransferEngine()
        val receiver = TransferEngine()
        val payload = ByteArray(250) { (it % 256).toByte() }
        val id = msgId()
        val k = key(id.joinToString(""))

        // Sender: chunk into 50-byte pieces → 5 chunks
        val handle = sender.beginSend(k, id, payload, chunkSize = 50)
        assertNotNull(handle)
        assertEquals(5, handle.totalChunks)

        // Receiver: receive chunks in order, ACK after each
        var lastResult: ChunkAcceptResult? = null
        for (chunk in handle.chunks) {
            lastResult = receiver.onChunkReceived(k, chunk.seqNum, chunk.totalChunks, chunk.payload)
            if (lastResult is ChunkAcceptResult.MessageComplete) break

            // Feed ACK back to sender
            val ack = lastResult as ChunkAcceptResult.Ack
            val update = sender.onAck(k, ack.ackSeq, ack.sackBitmask)
            // Not complete yet — should be Progress with more chunks
            if (update is TransferUpdate.Progress) {
                // Send any retransmit chunks (should be empty for in-order)
                assertTrue(update.chunksToSend.isEmpty() || update.ackedCount < handle.totalChunks)
            }
        }

        // Final result should be complete with matching payload
        assertIs<ChunkAcceptResult.MessageComplete>(lastResult)
        assertContentEquals(payload, (lastResult as ChunkAcceptResult.MessageComplete).reassembledPayload)
    }

    @Test
    fun outOfOrderChunksStillReassembleCorrectly() {
        val sender = TransferEngine()
        val receiver = TransferEngine()
        val payload = ByteArray(150) { (it % 256).toByte() }
        val id = msgId()
        val k = key(id.joinToString(""))

        val handle = sender.beginSend(k, id, payload, chunkSize = 50)
        assertNotNull(handle)
        assertEquals(3, handle.totalChunks)

        // Receiver gets chunks out of order: 2, 0, 1
        val chunks = handle.chunks
        val r2 = receiver.onChunkReceived(k, chunks[2].seqNum, chunks[2].totalChunks, chunks[2].payload)
        assertIs<ChunkAcceptResult.Ack>(r2) // not complete yet

        val r0 = receiver.onChunkReceived(k, chunks[0].seqNum, chunks[0].totalChunks, chunks[0].payload)
        assertIs<ChunkAcceptResult.Ack>(r0) // still missing chunk 1

        val r1 = receiver.onChunkReceived(k, chunks[1].seqNum, chunks[1].totalChunks, chunks[1].payload)
        assertIs<ChunkAcceptResult.MessageComplete>(r1)
        assertContentEquals(payload, r1.reassembledPayload)
    }

    @Test
    fun concurrentTransfersDoNotInterfere() {
        val sender = TransferEngine()
        val receiver = TransferEngine()

        val payloadA = "message-alpha".encodeToByteArray()
        val payloadB = "message-bravo".encodeToByteArray()
        val idA = ByteArray(16) { 0xAA.toByte() }
        val idB = ByteArray(16) { 0xBB.toByte() }
        val kA = key(idA.joinToString(""))
        val kB = key(idB.joinToString(""))

        val handleA = sender.beginSend(kA, idA, payloadA, chunkSize = 100)!!
        val handleB = sender.beginSend(kB, idB, payloadB, chunkSize = 100)!!

        // Interleave: receive B first, then A
        val rB = receiver.onChunkReceived(kB, 0, handleB.totalChunks, handleB.chunks[0].payload)
        val rA = receiver.onChunkReceived(kA, 0, handleA.totalChunks, handleA.chunks[0].payload)

        assertIs<ChunkAcceptResult.MessageComplete>(rB)
        assertIs<ChunkAcceptResult.MessageComplete>(rA)
        assertContentEquals(payloadA, rA.reassembledPayload)
        assertContentEquals(payloadB, rB.reassembledPayload)
    }

    @Test
    fun inboundSessionLimitRejectsExcessTransfers() {
        val receiver = TransferEngine(maxConcurrentInboundSessions = 2)

        val k1 = key("transfer-limit-aaa")
        val k2 = key("transfer-limit-bbb")
        val k3 = key("transfer-limit-ccc")

        // First two succeed (each with totalChunks=2 so they stay open)
        val r1 = receiver.onChunkReceived(k1, 0, 2, byteArrayOf(1))
        assertIs<ChunkAcceptResult.Ack>(r1)

        val r2 = receiver.onChunkReceived(k2, 0, 2, byteArrayOf(2))
        assertIs<ChunkAcceptResult.Ack>(r2)

        // Third is rejected (session limit)
        val r3 = receiver.onChunkReceived(k3, 0, 2, byteArrayOf(3))
        assertIs<ChunkAcceptResult.Rejected>(r3)
    }
}
