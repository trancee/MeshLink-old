package io.meshlink.transfer

/**
 * Sender-side state machine for a single multi-chunk transfer.
 * Tracks which chunks have been acknowledged, uses AIMD window for pacing,
 * and computes which chunks need (re)transmission.
 */
internal class TransferSession(
    val totalChunks: Int,
    initialWindow: Int = 1,
    minWindow: Int = 1,
    maxWindow: Int = Int.MAX_VALUE,
) {

    private val aimd = AimdController(initialWindow, minWindow, maxWindow)
    private val acked = BooleanArray(totalChunks)
    private var nextUnsent = 0
    private var highestAckSeq = -1
    private var failed = false

    fun nextChunksToSend(): List<Int> {
        if (isComplete() || failed) return emptyList()

        val toSend = mutableListOf<Int>()

        // First: retransmit sent-but-unacked chunks (gaps)
        for (i in 0 until nextUnsent) {
            if (!acked[i] && toSend.size < aimd.window) {
                toSend.add(i)
            }
        }

        // Then: send new chunks up to window
        while (nextUnsent < totalChunks && toSend.size < aimd.window) {
            toSend.add(nextUnsent++)
        }

        return toSend
    }

    fun onAck(ackSeq: Int, sackBitmask: ULong) {
        // Mark contiguous chunks as acked.
        // ackSeq < 0 or == 65535 (NO_CONTIGUOUS_ACK sentinel) means no contiguous reception.
        if (ackSeq in 0 until totalChunks) {
            for (i in 0..ackSeq.coerceAtMost(totalChunks - 1)) {
                acked[i] = true
            }
        }
        // Mark sack bits (0–63)
        // When ackSeq is the sentinel (65535 = no contiguous ack), SACK base is 0
        val base = if (ackSeq in 0 until totalChunks) ackSeq + 1 else 0
        for (offset in 0 until 64) {
            if (sackBitmask and (1uL shl offset) != 0uL) {
                val idx = base + offset
                if (idx < totalChunks) acked[idx] = true
            }
        }
        if (ackSeq in 0 until totalChunks && ackSeq > highestAckSeq) highestAckSeq = ackSeq
        aimd.onAck()
    }

    fun onTimeout() {
        aimd.onTimeout()
    }

    fun isComplete(): Boolean = acked.all { it }

    fun ackedCount(): Int = acked.count { it }

    fun isFailed(): Boolean = failed

    fun onInactivityTimeout() {
        failed = true
    }
}
