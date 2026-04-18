package io.meshlink.transfer

import io.meshlink.util.ByteArrayKey

/**
 * Manages the complete lifecycle of chunked message transfers:
 * outbound chunking + AIMD congestion control + retransmission,
 * and inbound reassembly + SACK tracking.
 *
 * Hides: AIMD window management, SACK bitmask computation, chunk reassembly
 * state, retransmission gap detection, stale transfer cleanup, and
 * outbound/inbound transfer bookkeeping.
 */
internal class TransferEngine(
    private val clock: () -> Long = { 0L },
    private val maxConcurrentInboundSessions: Int = 100,
    private val maxConcurrentOutbound: () -> Int = { Int.MAX_VALUE },
    private val ackWindowMin: Int = 2,
    private val ackWindowMax: Int = 16,
) {
    // Outbound state: messageId → transfer
    private val outbound = mutableMapOf<ByteArrayKey, OutboundState>()

    // Inbound state: messageId → reassembly
    private val inbound = mutableMapOf<ByteArrayKey, InboundState>()

    // FIND-05: Per-peer inbound session tracking to prevent a single peer
    // from exhausting all inbound slots.
    private val inboundCountByPeer = mutableMapOf<ByteArrayKey, Int>()
    private val maxInboundPerPeer: Int = maxConcurrentInboundSessions / 4

    // --- Outbound: chunking and sending ---

    fun beginSend(
        messageId: ByteArrayKey,
        rawMessageId: ByteArray,
        payload: ByteArray,
        chunkSize: Int,
    ): OutboundHandle? {
        // Check per-power-mode concurrent outbound transfer limit
        if (outbound.size >= maxConcurrentOutbound()) return null

        val chunks = if (payload.isEmpty()) {
            listOf(ByteArray(0))
        } else {
            payload.asSequence()
                .chunked(chunkSize)
                .map { it.toByteArray() }
                .toList()
        }
        val totalChunks = chunks.size
        val session = TransferSession(
            totalChunks,
            initialWindow = totalChunks.coerceAtMost(ackWindowMax),
            minWindow = ackWindowMin,
            maxWindow = ackWindowMax,
        )
        outbound[messageId] = OutboundState(session, chunks, rawMessageId, createdAtMillis = clock())
        val initialSeqs = session.nextChunksToSend()
        return OutboundHandle(
            messageId = rawMessageId,
            chunks = initialSeqs.map { seq -> ChunkData(seq, totalChunks, chunks[seq]) },
            totalChunks = totalChunks,
        )
    }

    fun onAck(messageId: ByteArrayKey, ackSeq: Int, sackBitmask: ULong): TransferUpdate {
        val state = outbound[messageId] ?: return TransferUpdate.Unknown
        state.session.onAck(ackSeq, sackBitmask)

        if (state.session.isComplete()) {
            outbound.remove(messageId)
            return TransferUpdate.Complete(state.messageId, state.session.ackedCount(), state.chunks.size)
        }

        val retransmit = state.session.nextChunksToSend()
        return TransferUpdate.Progress(
            ackedCount = state.session.ackedCount(),
            totalChunks = state.chunks.size,
            chunksToSend = retransmit.map { seq -> ChunkData(seq, state.chunks.size, state.chunks[seq]) },
        )
    }

    fun getOutboundRecipientInfo(messageId: ByteArrayKey): OutboundInfo? {
        val state = outbound[messageId] ?: return null
        return OutboundInfo(
            messageId = state.messageId,
            isComplete = state.session.isComplete(),
            isFailed = state.session.isFailed(),
        )
    }

    fun removeOutbound(messageId: ByteArrayKey) {
        outbound.remove(messageId)
    }

    // --- Inbound: reassembly ---

    fun onChunkReceived(
        messageId: ByteArrayKey,
        seqNum: Int,
        totalChunks: Int,
        chunkPayload: ByteArray,
        fromPeerId: ByteArrayKey = ByteArrayKey(ByteArray(0)),
    ): ChunkAcceptResult {
        val existing = inbound[messageId]
        if (existing == null) {
            // Global cap
            if (inbound.size >= maxConcurrentInboundSessions) {
                return ChunkAcceptResult.Rejected
            }
            // FIND-05: Per-peer cap to prevent a single peer from exhausting
            // all inbound slots (DoS via reassembly table exhaustion).
            val peerCount = inboundCountByPeer[fromPeerId] ?: 0
            if (fromPeerId.bytes.isNotEmpty() && peerCount >= maxInboundPerPeer) {
                return ChunkAcceptResult.Rejected
            }
        }
        val state = existing ?: InboundState(totalChunks, createdAtMillis = clock(), fromPeerId = fromPeerId).also {
            inbound[messageId] = it
            if (fromPeerId.bytes.isNotEmpty()) {
                inboundCountByPeer[fromPeerId] = (inboundCountByPeer[fromPeerId] ?: 0) + 1
            }
        }
        // C2-FIX: Reject out-of-range sequence numbers to prevent unbounded map growth
        // and unkillable sessions from malicious or buggy senders.
        if (seqNum !in 0 until totalChunks) return ChunkAcceptResult.Rejected
        state.chunks[seqNum] = chunkPayload
        state.sackTracker.record(seqNum)

        val status = state.sackTracker.status()

        if (state.sackTracker.isComplete()) {
            inbound.remove(messageId)
            decrementPeerCount(state.fromPeerId)
            val totalSize = (0 until state.totalChunks).sumOf { state.chunks[it]!!.size }
            val fullPayload = ByteArray(totalSize)
            var offset = 0
            for (i in 0 until state.totalChunks) {
                val chunk = state.chunks[i]!!
                chunk.copyInto(fullPayload, offset)
                offset += chunk.size
            }
            return ChunkAcceptResult.MessageComplete(
                ackSeq = status.ackSeq,
                sackBitmask = status.sackBitmask,
                reassembledPayload = fullPayload,
            )
        }

        return ChunkAcceptResult.Ack(
            ackSeq = status.ackSeq,
            sackBitmask = status.sackBitmask,
        )
    }

    // --- Sweep stale ---

    fun sweepStaleOutbound(maxAgeMillis: Long): List<ByteArrayKey> {
        val now = clock()
        val stale = outbound.entries
            .filter { (now - it.value.createdAtMillis) >= maxAgeMillis }
            .map { it.key }
        stale.forEach { outbound.remove(it) }
        return stale
    }

    fun sweepStaleInbound(maxAgeMillis: Long): List<ByteArrayKey> {
        val now = clock()
        val stale = inbound.entries
            .filter { (now - it.value.createdAtMillis) >= maxAgeMillis }
            .map { it.key }
        stale.forEach {
            inbound[it]?.let { state -> decrementPeerCount(state.fromPeerId) }
            inbound.remove(it)
        }
        return stale
    }

    // --- State ---

    fun getInboundTotalChunks(messageId: ByteArrayKey): Int? =
        inbound[messageId]?.totalChunks

    val outboundCount: Int get() = outbound.size
    val inboundCount: Int get() = inbound.size

    fun hasCapacity(): Boolean = outbound.size < maxConcurrentOutbound()

    fun outboundBufferBytes(): Int =
        outbound.values.sumOf { s -> s.chunks.sumOf { it.size } }

    fun inboundBufferBytes(): Int =
        inbound.values.sumOf { s -> s.chunks.values.sumOf { it.size } }

    fun clearAll() {
        outbound.clear()
        inbound.clear()
        inboundCountByPeer.clear()
    }

    /** Decrement the per-peer inbound session count. */
    private fun decrementPeerCount(peerId: ByteArrayKey) {
        if (peerId.bytes.isEmpty()) return
        val count = (inboundCountByPeer[peerId] ?: return) - 1
        if (count <= 0) {
            inboundCountByPeer.remove(peerId)
        } else {
            inboundCountByPeer[peerId] = count
        }
    }

    // --- Internal state classes ---

    private class OutboundState(
        val session: TransferSession,
        val chunks: List<ByteArray>,
        val messageId: ByteArray,
        val createdAtMillis: Long,
    )

    private class InboundState(
        val totalChunks: Int,
        val createdAtMillis: Long,
        val fromPeerId: ByteArrayKey = ByteArrayKey(ByteArray(0)),
    ) {
        val chunks = mutableMapOf<Int, ByteArray>()
        val sackTracker = SackTracker(totalChunks)
    }
}

// --- Result types ---

internal data class OutboundHandle(
    val messageId: ByteArray,
    val chunks: List<ChunkData>,
    val totalChunks: Int,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is OutboundHandle) return false
        return totalChunks == other.totalChunks &&
            messageId.contentEquals(other.messageId) &&
            chunks == other.chunks
    }

    override fun hashCode(): Int {
        var result = messageId.contentHashCode()
        result = 31 * result + chunks.hashCode()
        result = 31 * result + totalChunks
        return result
    }
}

internal data class ChunkData(
    val seqNum: Int,
    val totalChunks: Int,
    val payload: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ChunkData) return false
        return seqNum == other.seqNum &&
            totalChunks == other.totalChunks &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = seqNum
        result = 31 * result + totalChunks
        result = 31 * result + payload.contentHashCode()
        return result
    }
}

internal sealed interface TransferUpdate {
    data class Complete(val messageId: ByteArray, val ackedCount: Int, val totalChunks: Int) : TransferUpdate {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Complete) return false
            return ackedCount == other.ackedCount &&
                totalChunks == other.totalChunks &&
                messageId.contentEquals(other.messageId)
        }

        override fun hashCode(): Int {
            var result = messageId.contentHashCode()
            result = 31 * result + ackedCount
            result = 31 * result + totalChunks
            return result
        }
    }

    data class Progress(
        val ackedCount: Int,
        val totalChunks: Int,
        val chunksToSend: List<ChunkData>,
    ) : TransferUpdate
    data object Unknown : TransferUpdate
}

internal sealed interface ChunkAcceptResult {
    data class Ack(val ackSeq: Int, val sackBitmask: ULong) : ChunkAcceptResult
    data class MessageComplete(
        val ackSeq: Int,
        val sackBitmask: ULong,
        val reassembledPayload: ByteArray,
    ) : ChunkAcceptResult {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is MessageComplete) return false
            return ackSeq == other.ackSeq &&
                sackBitmask == other.sackBitmask &&
                reassembledPayload.contentEquals(other.reassembledPayload)
        }

        override fun hashCode(): Int {
            var result = ackSeq
            result = 31 * result + sackBitmask.hashCode()
            result = 31 * result + reassembledPayload.contentHashCode()
            return result
        }
    }

    data object Rejected : ChunkAcceptResult
}

internal data class OutboundInfo(
    val messageId: ByteArray,
    val isComplete: Boolean,
    val isFailed: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is OutboundInfo) return false
        return isComplete == other.isComplete &&
            isFailed == other.isFailed &&
            messageId.contentEquals(other.messageId)
    }

    override fun hashCode(): Int {
        var result = messageId.contentHashCode()
        result = 31 * result + isComplete.hashCode()
        result = 31 * result + isFailed.hashCode()
        return result
    }
}
