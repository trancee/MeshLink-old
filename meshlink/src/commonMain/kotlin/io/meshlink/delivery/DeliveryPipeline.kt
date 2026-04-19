package io.meshlink.delivery

import io.meshlink.crypto.ReplayGuard
import io.meshlink.diagnostics.DiagnosticCode
import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.diagnostics.Severity
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.DeliveryOutcome
import io.meshlink.util.monotonicMillis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Outcome of processing an inbound delivery acknowledgment. */
internal sealed interface AckResult {
    /** The ack confirmed delivery of a message originated by this peer. */
    data class Confirmed(val messageId: ByteArrayKey) : AckResult

    /** The ack confirmed delivery and must be relayed to [relayTo]. */
    data class ConfirmedAndRelay(val messageId: ByteArrayKey, val relayTo: ByteArray) : AckResult {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ConfirmedAndRelay) return false
            return messageId == other.messageId && relayTo.contentEquals(other.relayTo)
        }

        override fun hashCode(): Int = 31 * messageId.hashCode() + relayTo.contentHashCode()
    }

    /** The ack arrived after the message was already completed or timed out. */
    data class Late(val messageId: ByteArrayKey) : AckResult
}

/** Outcome of buffering a message for deferred send. */
internal sealed interface BufferResult {
    /** The message was successfully buffered. */
    data object Buffered : BufferResult

    /** An older message was evicted to make room. */
    data object Evicted : BufferResult
}

/** A message queued for deferred delivery while the mesh is paused or a route is pending. */
internal data class PendingMessage(
    val recipient: ByteArray,
    val payload: ByteArray,
    val messageId: ByteArray,
    val enqueueTimeMillis: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PendingMessage) return false
        return enqueueTimeMillis == other.enqueueTimeMillis &&
            recipient.contentEquals(other.recipient) &&
            payload.contentEquals(other.payload) &&
            messageId.contentEquals(other.messageId)
    }

    override fun hashCode(): Int {
        var result = recipient.contentHashCode()
        result = 31 * result + payload.contentHashCode()
        result = 31 * result + messageId.contentHashCode()
        result = 31 * result + enqueueTimeMillis.hashCode()
        return result
    }
}

/**
 * Consolidated delivery pipeline owning: delivery state tracking,
 * tombstones (late-ACK detection), deadline timers, reverse-path relay,
 * replay guards, inbound rate limiting, and store-and-forward buffering.
 *
 * MeshLink delegates all delivery-outcome decisions to this pipeline
 * and pattern-matches on [AckResult] to drive wire-level actions and
 * Flow emissions.
 */
internal class DeliveryPipeline(
    private val clock: () -> Long = { monotonicMillis() },
    private val tombstoneWindowMillis: Long = 120_000L,
    private val diagnosticSink: DiagnosticSink,
    private val replayGuardMaxEntries: Int = 1_000,
) {
    companion object {
        /** Sliding window for inbound rate limiting. */
        private const val RATE_WINDOW_MILLIS = 60_000L
    }

    // -- Delivery tracking (was DeliveryTracker) --
    private enum class DeliveryState { PENDING, RESOLVED }

    private val deliveryStates = mutableMapOf<ByteArrayKey, DeliveryState>()

    // -- Tombstone set (was TombstoneSet) --
    private val tombstoneEntries = mutableMapOf<ByteArrayKey, Long>()

    // -- Deadline timers (was DeliveryDeadlineTimer) --
    private val deadlineTimers = mutableMapOf<ByteArrayKey, Job>()

    // -- Other state --
    private data class ReversePathEntry(val fromPeerId: ByteArray, val timestampMillis: Long) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ReversePathEntry) return false
            return timestampMillis == other.timestampMillis && fromPeerId.contentEquals(other.fromPeerId)
        }
        override fun hashCode(): Int = 31 * fromPeerId.contentHashCode() + timestampMillis.hashCode()
    }
    private val routedMsgSources = mutableMapOf<ByteArrayKey, ReversePathEntry>()
    private val inboundReplayGuards = mutableMapOf<ByteArrayKey, ReplayGuard>()
    private val replayGuardLastAccess = mutableMapOf<ByteArrayKey, Long>()
    private val inboundRateCounts = mutableMapOf<ByteArrayKey, List<Long>>()
    private val pendingMessages = mutableMapOf<ByteArrayKey, MutableList<PendingMessage>>()

    // ── Outbound delivery registration ────────────────────────────

    fun registerOutbound(
        scope: CoroutineScope,
        key: ByteArrayKey,
        deadlineMillis: Long,
        onTimeout: ((ByteArrayKey) -> Unit)? = null,
    ) {
        deliveryStates[key] = DeliveryState.PENDING
        if (deadlineMillis > 0) {
            startDeadlineTimer(scope, key, deadlineMillis, onTimeout)
        }
    }

    // ── ACK processing ────────────────────────────────────────────

    fun processAck(key: ByteArrayKey): AckResult {
        if (isTombstoned(key)) return AckResult.Late(key)
        val source = routedMsgSources.remove(key)?.fromPeerId
        val outcome = recordOutcome(key, DeliveryOutcome.CONFIRMED)
        if (outcome != null || !deliveryStates.containsKey(key)) {
            cancelDeadline(key)
            if (outcome != null) addTombstone(key)
            return if (source != null) {
                AckResult.ConfirmedAndRelay(key, source)
            } else {
                AckResult.Confirmed(key)
            }
        }
        // Already resolved → late
        addTombstone(key)
        return AckResult.Late(key)
    }

    // ── Failure recording ─────────────────────────────────────────

    fun recordFailure(key: ByteArrayKey, outcome: DeliveryOutcome): Boolean {
        val result = recordOutcome(key, outcome)
        if (result != null) addTombstone(key)
        return result != null
    }

    fun cancelDeadline(key: ByteArrayKey) {
        deadlineTimers.remove(key)?.cancel()
    }

    fun cancelAllDeadlines() {
        for ((_, job) in deadlineTimers) job.cancel()
        deadlineTimers.clear()
    }

    // ── Reverse path tracking ─────────────────────────────────────

    fun recordReversePath(messageId: ByteArrayKey, fromPeerId: ByteArray) {
        routedMsgSources[messageId] = ReversePathEntry(fromPeerId, clock())
    }

    // ── Replay guard ──────────────────────────────────────────────

    fun checkReplay(originId: ByteArrayKey, counter: ULong): Boolean {
        if (counter == 0uL) return true
        val guard = inboundReplayGuards.getOrPut(originId) {
            // Evict oldest entry if at capacity
            if (inboundReplayGuards.size >= replayGuardMaxEntries) {
                val oldest = replayGuardLastAccess.minByOrNull { it.value }?.key
                if (oldest != null) {
                    inboundReplayGuards.remove(oldest)
                    replayGuardLastAccess.remove(oldest)
                }
            }
            ReplayGuard()
        }
        replayGuardLastAccess[originId] = clock()
        return guard.check(counter)
    }

    // ── Inbound rate limiting ─────────────────────────────────────

    fun checkInboundRate(originId: ByteArrayKey, limitPerMinute: Int): Boolean {
        if (limitPerMinute <= 0) return true
        val now = clock()
        val pruned = (inboundRateCounts[originId] ?: emptyList())
            .filter { now - it <= RATE_WINDOW_MILLIS }
        if (pruned.size >= limitPerMinute) {
            inboundRateCounts[originId] = pruned
            return false
        }
        inboundRateCounts[originId] = pruned + now
        return true
    }

    // ── Store-and-forward ─────────────────────────────────────────

    fun bufferPending(
        recipientId: ByteArrayKey,
        recipient: ByteArray,
        payload: ByteArray,
        messageId: ByteArray,
        capacity: Int,
    ): BufferResult {
        val list = pendingMessages.getOrPut(recipientId) { mutableListOf() }
        list.add(PendingMessage(recipient, payload, messageId, clock()))
        return if (list.size > capacity) {
            list.removeAt(0)
            BufferResult.Evicted
        } else {
            BufferResult.Buffered
        }
    }

    fun flushPending(recipientId: ByteArrayKey, ttlMillis: Long): List<PendingMessage> {
        val msgs = pendingMessages.remove(recipientId) ?: return emptyList()
        val now = clock()
        return if (ttlMillis > 0) msgs.filter { now - it.enqueueTimeMillis < ttlMillis } else msgs
    }

    fun sweepExpiredPending(ttlMillis: Long): List<PendingMessage> {
        if (ttlMillis <= 0) return emptyList()
        val now = clock()
        val expired = mutableListOf<PendingMessage>()
        val emptyKeys = mutableListOf<ByteArrayKey>()
        for ((peerId, messages) in pendingMessages) {
            val iter = messages.iterator()
            while (iter.hasNext()) {
                val msg = iter.next()
                if ((now - msg.enqueueTimeMillis) >= ttlMillis) {
                    expired.add(msg)
                    iter.remove()
                }
            }
            if (messages.isEmpty()) emptyKeys.add(peerId)
        }
        for (key in emptyKeys) pendingMessages.remove(key)
        return expired
    }

    val pendingCount: Int
        get() = pendingMessages.values.sumOf { it.size }

    // ── Cleanup ───────────────────────────────────────────────────

    /**
     * Clears all delivery state including replay guards.
     *
     * WARNING: Calling this resets per-peer replay protection. An attacker
     * who can trigger a reconnect may be able to replay previously accepted
     * messages. Callers should ensure transport-layer replay guards
     * (TransportCipher nonce counters) remain intact across reconnects.
     */
    fun clear() {
        deliveryStates.clear()
        for ((_, job) in deadlineTimers) job.cancel()
        deadlineTimers.clear()
        routedMsgSources.clear()
        inboundReplayGuards.clear()
        replayGuardLastAccess.clear()
        inboundRateCounts.clear()
        pendingMessages.clear()
        tombstoneEntries.clear()
    }

    /**
     * Remove expired tombstone entries. Returns the number of entries swept.
     * Should be called periodically from state-management paths.
     */
    fun sweepTombstones(): Int {
        val now = clock()
        val expired = tombstoneEntries.entries.filter { now >= it.value }
        for ((key, _) in expired) tombstoneEntries.remove(key)
        return expired.size
    }

    /**
     * Remove reverse-path entries older than [ttlMillis]. Returns the count swept.
     */
    fun sweepReversePaths(ttlMillis: Long): Int {
        val cutoff = clock() - ttlMillis
        val expired = routedMsgSources.entries.filter { it.value.timestampMillis < cutoff }
        for ((key, _) in expired) routedMsgSources.remove(key)
        return expired.size
    }

    /**
     * Remove inbound rate-count entries with no recent activity. Returns the count swept.
     */
    fun sweepInboundRateCounts(): Int {
        val now = clock()
        val dormant = inboundRateCounts.entries.filter { entry ->
            entry.value.isEmpty() || entry.value.all { now - it > RATE_WINDOW_MILLIS }
        }
        for ((key, _) in dormant) inboundRateCounts.remove(key)
        return dormant.size
    }

    /**
     * Remove resolved delivery states that have been tombstoned. Returns the count swept.
     */
    fun sweepResolvedDeliveryStates(): Int {
        val now = clock()
        val swept = deliveryStates.entries.filter { entry ->
            entry.value == DeliveryState.RESOLVED &&
                (tombstoneEntries[entry.key]?.let { now >= it } ?: true)
        }
        for ((key, _) in swept) deliveryStates.remove(key)
        return swept.size
    }

    // ── Private: delivery state tracking ──────────────────────────

    private fun recordOutcome(key: ByteArrayKey, outcome: DeliveryOutcome): DeliveryOutcome? {
        val state = deliveryStates[key] ?: return null
        if (state != DeliveryState.PENDING) return null
        deliveryStates[key] = DeliveryState.RESOLVED
        return outcome
    }

    // ── Private: tombstone set ────────────────────────────────────

    private fun addTombstone(messageId: ByteArrayKey) {
        tombstoneEntries[messageId] = clock() + tombstoneWindowMillis
    }

    private fun isTombstoned(messageId: ByteArrayKey): Boolean {
        val expiry = tombstoneEntries[messageId] ?: return false
        if (clock() >= expiry) {
            tombstoneEntries.remove(messageId)
            return false
        }
        return true
    }

    // ── Private: deadline timers ──────────────────────────────────

    private fun startDeadlineTimer(
        scope: CoroutineScope,
        messageKey: ByteArrayKey,
        deadlineMillis: Long,
        onTimeout: ((ByteArrayKey) -> Unit)? = null,
    ) {
        if (deadlineTimers.containsKey(messageKey)) return

        deadlineTimers[messageKey] = scope.launch {
            delay(deadlineMillis)
            val outcome = recordOutcome(messageKey, DeliveryOutcome.FAILED_DELIVERY_TIMEOUT)
            if (outcome != null) {
                diagnosticSink.emit(
                    DiagnosticCode.DELIVERY_TIMEOUT,
                    Severity.WARN,
                ) { "messageId=$messageKey, deadlineMillis=$deadlineMillis" }
                onTimeout?.invoke(messageKey)
            }
            deadlineTimers.remove(messageKey)
        }
    }
}
