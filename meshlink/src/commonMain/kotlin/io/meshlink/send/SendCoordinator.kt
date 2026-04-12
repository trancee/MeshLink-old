package io.meshlink.send

import io.meshlink.config.MeshLinkConfig
import io.meshlink.crypto.SealResult
import io.meshlink.crypto.SecurityEngine
import io.meshlink.delivery.DeliveryPipeline
import io.meshlink.diagnostics.DiagnosticCode
import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.diagnostics.Severity
import io.meshlink.dispatch.OutboundTracker
import io.meshlink.model.Message
import io.meshlink.model.MessageId
import io.meshlink.model.QueueReason
import io.meshlink.model.SendResult
import io.meshlink.model.TransferFailure
import io.meshlink.routing.RouteCoordinator
import io.meshlink.routing.RoutingEngine
import io.meshlink.transfer.TransferEngine
import io.meshlink.util.AppIdFilter
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.DeliveryOutcome
import io.meshlink.util.PauseManager
import io.meshlink.util.PayloadEnvelope
import io.meshlink.util.RateLimitPolicy
import io.meshlink.util.toKey
import io.meshlink.wire.WireCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Owns the outbound message pipeline: policy evaluation, E2E encryption,
 * chunking, and dispatch to the transport layer.
 *
 * Extracted from MeshLink to reduce its orchestration surface. Side-effectful
 * I/O (BLE send, flow emissions) is delegated via function-type callbacks
 * injected at construction.
 */
internal class SendCoordinator(
    private val transferEngine: TransferEngine,
    private val outboundTracker: OutboundTracker,
    private val deliveryPipeline: DeliveryPipeline,
    private val routingEngine: RoutingEngine,
    private val routeCoordinator: RouteCoordinator,
    private val pauseManager: PauseManager,
    private val payloadEnvelope: PayloadEnvelope,
    private val securityEngine: SecurityEngine?,
    private val diagnosticSink: DiagnosticSink,
    private val config: MeshLinkConfig,
    private val localPeerId: ByteArray,
    private val rateLimitPolicy: RateLimitPolicy,
    // Callbacks
    private val transportSend: suspend (peerId: ByteArray, frame: ByteArray) -> Unit,
    private val emitFailure: (TransferFailure) -> Unit,
    private val emitMessage: suspend (Message) -> Unit,
    private val onBufferPressure: () -> Unit,
    private val requestHighPriority: suspend (peerId: ByteArray) -> Unit,
) {

    /** Constructed internally — callers don't need to wire lambda params. */
    private val sendPolicyChain = SendPolicyChain(
        bufferCapacity = config.bufferCapacity,
        localPeerId = localPeerId,
        isPaused = { pauseManager.isPaused },
        checkSendRate = { rateLimitPolicy.checkSend(it) },
        checkCircuitBreaker = { rateLimitPolicy.checkCircuitBreaker() },
        resolveNextHop = { routingEngine.resolveNextHop(it) },
        peerPublicKey = securityEngine?.let { se ->
            val lookup: (ByteArrayKey) -> ByteArray? = { recipientId ->
                se.peerPublicKey(recipientId)
            }
            lookup
        },
    )

    /** Constructed internally — callers don't need to wire lambda params. */
    private val broadcastPolicyChain = BroadcastPolicyChain(
        bufferCapacity = config.bufferCapacity,
        checkBroadcastRate = { rateLimitPolicy.checkBroadcast() },
        signData = securityEngine?.let { se -> { data: ByteArray -> se.sign(data) } },
        appIdHash = config.appId?.let { AppIdFilter.hash(it) } ?: ByteArray(8),
        localPeerId = localPeerId,
        markAsSeen = { routingEngine.isDuplicate(it) },
    )

    private val pendingMessages = mutableMapOf<ByteArrayKey, MutableList<PendingSend>>()

    private data class PendingSend(
        val recipient: ByteArray,
        val payload: ByteArray,
    )

    // ── Broadcast ───────────────────────────────────────────────

    fun broadcast(
        scope: CoroutineScope,
        payload: ByteArray,
        maxHops: UByte,
        priority: Byte,
    ): Result<MessageId> {
        val effectiveHops = minOf(maxHops, config.broadcastTtl)
        return when (val decision = broadcastPolicyChain.evaluate(payload, effectiveHops, priority)) {
            is BroadcastDecision.BufferFull ->
                Result.failure(IllegalArgumentException("bufferFull"))
            is BroadcastDecision.RateLimited -> {
                diagnosticSink.emit(DiagnosticCode.RATE_LIMIT_HIT, Severity.WARN, "broadcast rate limit exceeded")
                Result.failure(IllegalStateException("Broadcast rate limit exceeded"))
            }
            is BroadcastDecision.Proceed -> {
                for (peerId in routingEngine.presence.allPeerIds()) {
                    scope.launch { transportSend(peerId.bytes, decision.encodedFrame) }
                }
                Result.success(MessageId.fromBytes(decision.messageId))
            }
        }
    }

    // ── Unicast ─────────────────────────────────────────────────

    fun send(
        scope: CoroutineScope,
        recipient: ByteArray,
        payload: ByteArray,
        priority: Byte = 0,
    ): Result<SendResult> {
        return when (val decision = sendPolicyChain.evaluate(recipient, payload.size)) {
            is SendDecision.BufferFull -> {
                val failureId = MessageId.random()
                scope.launch { emitFailure(TransferFailure(failureId, DeliveryOutcome.FAILED_BUFFER_FULL)) }
                Result.failure(IllegalArgumentException("bufferFull"))
            }
            is SendDecision.Loopback -> {
                val messageId = MessageId.random()
                scope.launch { emitMessage(Message(senderId = recipient, payload = payload)) }
                Result.success(SendResult.Sent(messageId))
            }
            is SendDecision.Paused -> {
                pauseManager.queueSend(recipient, payload)
                Result.success(SendResult.Queued(MessageId.random(), QueueReason.PAUSED))
            }
            is SendDecision.RateLimited -> {
                diagnosticSink.emit(DiagnosticCode.RATE_LIMIT_HIT, Severity.WARN, "recipient=${decision.key}")
                Result.failure(IllegalStateException("Rate limit exceeded"))
            }
            is SendDecision.CircuitBreakerOpen ->
                Result.failure(IllegalStateException("Circuit breaker open — transport circuit tripped"))
            is SendDecision.Routed ->
                doRoutedSend(scope, recipient, payload, decision.nextHopId, priority)
            is SendDecision.Unreachable -> {
                val destKey = recipient.toKey()
                pendingMessages.getOrPut(destKey) { mutableListOf() }.add(PendingSend(recipient, payload))
                scope.launch { routeCoordinator.broadcastKeepalive() }
                Result.success(SendResult.Queued(MessageId.random(), QueueReason.ROUTE_PENDING))
            }
            is SendDecision.MissingPublicKey ->
                Result.failure(IllegalStateException("Recipient public key unknown"))
            is SendDecision.Direct ->
                doDirectSend(scope, recipient, payload, priority)
        }
    }

    // ── Pending message drain ───────────────────────────────────

    fun flushPendingFor(destination: ByteArrayKey, scope: CoroutineScope) {
        val pending = pendingMessages.remove(destination) ?: return
        for (msg in pending) {
            send(scope, msg.recipient, msg.payload)
        }
    }

    /** Clear pending message queue (called on stop/restart). */
    fun clearPending() {
        pendingMessages.clear()
    }

    // ── Chunk dispatch (used by resume + MessageDispatcher) ───

    fun dispatchChunks(
        scope: CoroutineScope,
        recipient: ByteArray,
        chunks: List<io.meshlink.transfer.ChunkData>,
        messageId: ByteArray,
    ) {
        scope.launch { requestHighPriority(recipient) }
        for (chunk in chunks) {
            val encoded = WireCodec.encodeChunk(
                messageId = messageId,
                sequenceNumber = chunk.seqNum.toUShort(),
                totalChunks = chunk.totalChunks.toUShort(),
                payload = chunk.payload,
            )
            scope.launch { transportSend(recipient, encoded) }
        }
    }

    // ── Internal send methods ───────────────────────────────────

    @Suppress("UNUSED_PARAMETER")
    private fun doDirectSend(
        scope: CoroutineScope,
        recipient: ByteArray,
        payload: ByteArray,
        priority: Byte = 0,
    ): Result<SendResult> {
        val messageId = MessageId.random().bytes
        val key = messageId.toKey()
        deliveryPipeline.registerOutbound(scope, key, config.deliveryTimeoutMillis) { expiredKey ->
            emitFailure(TransferFailure(MessageId.fromBytes(expiredKey.bytes), DeliveryOutcome.FAILED_DELIVERY_TIMEOUT))
            transferEngine.removeOutbound(expiredKey)
            outboundTracker.removeRecipient(expiredKey)
            outboundTracker.removeNextHop(expiredKey)?.let { nextHop ->
                routingEngine.recordNextHopFailure(nextHop)
            }
        }

        val wirePayload = wrapAndSeal(recipient.toKey(), payload)
        val chunkSize = config.mtu - WireCodec.CHUNK_HEADER_SIZE_FIRST
        val handle = transferEngine.beginSend(key, messageId, wirePayload, chunkSize)
            ?: return Result.failure(IllegalStateException("Concurrent transfer limit exceeded"))
        outboundTracker.registerRecipient(key, recipient)

        onBufferPressure()
        dispatchChunks(scope, recipient, handle.chunks, messageId)

        return Result.success(SendResult.Sent(MessageId.fromBytes(messageId)))
    }

    private fun doRoutedSend(
        scope: CoroutineScope,
        destination: ByteArray,
        payload: ByteArray,
        nextHopId: ByteArrayKey,
        priority: Byte = 0,
    ): Result<SendResult> {
        val messageId = MessageId.random()
        val key = messageId.bytes.toKey()
        outboundTracker.registerNextHop(key, nextHopId)

        val wirePayload = wrapAndSeal(destination.toKey(), payload)
        val encoded = WireCodec.encodeRoutedMessage(
            messageId = messageId.bytes,
            origin = localPeerId,
            destination = destination,
            hopLimit = config.maxHops,
            visitedList = if (config.visitedListEnabled) listOf(localPeerId) else emptyList(),
            payload = wirePayload,
            replayCounter = outboundTracker.advanceReplayCounter(),
            priority = priority,
        )
        scope.launch { transportSend(nextHopId.bytes, encoded) }
        return Result.success(SendResult.Sent(messageId))
    }

    private fun wrapAndSeal(recipientId: ByteArrayKey, payload: ByteArray): ByteArray {
        val envelopedPayload = payloadEnvelope.wrap(payload)
        return when (val sr = securityEngine?.seal(recipientId, envelopedPayload)) {
            is SealResult.Sealed -> sr.ciphertext
            else -> envelopedPayload
        }
    }
}
