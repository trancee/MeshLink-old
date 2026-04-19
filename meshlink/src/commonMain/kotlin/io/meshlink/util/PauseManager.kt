package io.meshlink.util

/** Outcome of enqueuing a message while the mesh is paused. */
internal sealed interface QueueResult {
    /** The message was successfully queued. */
    data object Queued : QueueResult

    /** An older queued message was evicted to make room. */
    data object Evicted : QueueResult
}

/** Snapshot of all messages queued during a pause, used on resume. */
internal data class PauseSnapshot(
    val pendingSends: List<PausedSend>,
    val pendingRelays: List<PauseManager.RelayEntry>,
)

/** A send operation queued while the mesh was paused. (FIND-18: includes messageId for failure correlation.) */
internal data class PausedSend(
    val recipient: ByteArray,
    val payload: ByteArray,
    val messageId: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PausedSend) return false
        return recipient.contentEquals(other.recipient) &&
            payload.contentEquals(other.payload) &&
            messageId.contentEquals(other.messageId)
    }

    override fun hashCode(): Int {
        var result = recipient.contentHashCode()
        result = 31 * result + payload.contentHashCode()
        result = 31 * result + messageId.contentHashCode()
        return result
    }
}

/**
 * Manages pause/resume state and the two queues that accumulate
 * while the mesh is paused: outbound sends and relay forwards.
 *
 * MeshLink checks [isPaused] before sending, queues via
 * [queueSend]/[queueRelay], and drains via [resume] which returns
 * a [PauseSnapshot] of everything that was queued.
 */
internal class PauseManager(
    private val sendQueueCapacity: Int = Int.MAX_VALUE,
    private val relayQueueCapacity: Int = 100,
) {
    private var _paused = false
    private val sendQueue = mutableListOf<PausedSend>()
    data class RelayEntry(
        val nextHop: ByteArray,
        val frame: ByteArray,
        val priority: Byte = 0,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is RelayEntry) return false
            return priority == other.priority &&
                nextHop.contentEquals(other.nextHop) &&
                frame.contentEquals(other.frame)
        }

        override fun hashCode(): Int {
            var result = nextHop.contentHashCode()
            result = 31 * result + frame.contentHashCode()
            result = 31 * result + priority
            return result
        }
    }

    private val relayQueue = mutableListOf<RelayEntry>()

    val isPaused: Boolean get() = _paused
    val sendQueueSize: Int get() = sendQueue.size
    val relayQueueSize: Int get() = relayQueue.size

    fun pause() {
        _paused = true
    }

    fun resume(): PauseSnapshot {
        _paused = false
        val sends = sendQueue.toList()
        val relays = relayQueue.toList()
        sendQueue.clear()
        relayQueue.clear()
        return PauseSnapshot(sends, relays)
    }

    fun queueSend(recipient: ByteArray, payload: ByteArray, messageId: ByteArray = ByteArray(0)): QueueResult {
        sendQueue.add(PausedSend(recipient, payload, messageId))
        return if (sendQueue.size > sendQueueCapacity) {
            sendQueue.removeAt(0)
            QueueResult.Evicted
        } else {
            QueueResult.Queued
        }
    }

    fun queueRelay(nextHop: ByteArray, frame: ByteArray, priority: Byte = 0): QueueResult {
        relayQueue.add(RelayEntry(nextHop, frame, priority))
        return if (relayQueue.size > relayQueueCapacity) {
            // Evict the lowest-priority entry (lowest priority value first, then FIFO)
            val lowestIdx = relayQueue.indices.minByOrNull { relayQueue[it].priority } ?: 0
            relayQueue.removeAt(lowestIdx)
            QueueResult.Evicted
        } else {
            QueueResult.Queued
        }
    }

    fun drainSendQueue(): List<PausedSend> {
        val items = sendQueue.toList()
        sendQueue.clear()
        return items
    }

    fun clear() {
        sendQueue.clear()
        relayQueue.clear()
    }
}
