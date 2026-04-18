package io.meshlink.engine

import io.meshlink.config.MeshLinkConfig
import io.meshlink.crypto.RotationResult
import io.meshlink.crypto.SealResult
import io.meshlink.crypto.SecurityEngine
import io.meshlink.delivery.AckResult
import io.meshlink.delivery.DeliveryPipeline
import io.meshlink.diagnostics.DiagnosticCode
import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.diagnostics.Severity
import io.meshlink.dispatch.InboundValidator
import io.meshlink.dispatch.OutboundTracker
import io.meshlink.model.KeyChangeEvent
import io.meshlink.model.Message
import io.meshlink.model.MessageId
import io.meshlink.model.QueueReason
import io.meshlink.model.SendResult
import io.meshlink.model.TransferFailure
import io.meshlink.model.TransferProgress
import io.meshlink.routing.NextHopResult
import io.meshlink.routing.RouteCoordinator
import io.meshlink.routing.RoutingEngine
import io.meshlink.send.BroadcastDecision
import io.meshlink.send.BroadcastPolicyChain
import io.meshlink.send.SendDecision
import io.meshlink.send.SendPolicyChain
import io.meshlink.transfer.ChunkAcceptResult
import io.meshlink.transfer.ChunkData
import io.meshlink.transfer.TransferEngine
import io.meshlink.transfer.TransferUpdate
import io.meshlink.util.AppIdFilter
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.Compressor
import io.meshlink.util.DeliveryOutcome
import io.meshlink.util.PauseManager
import io.meshlink.util.PayloadEnvelope
import io.meshlink.util.RateLimitPolicy
import io.meshlink.util.toHex
import io.meshlink.util.toKey
import io.meshlink.wire.ChunkCodec
import io.meshlink.wire.ControlCodec
import io.meshlink.wire.MessagingCodec
import io.meshlink.wire.RotationAnnouncement
import io.meshlink.wire.RoutingCodec
import io.meshlink.wire.WireConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

private const val NEXTHOP_UNRELIABLE_THRESHOLD = 0.5
private const val NEXTHOP_MIN_SAMPLES = 3

/** Wire sentinel: no contiguous chunks received from seq 0. */
private val NO_CONTIGUOUS_ACK: UShort = UShort.MAX_VALUE

/**
 * Owns the complete message lifecycle: inbound frame dispatch (type
 * routing, validation, decryption, reassembly) and outbound message
 * pipeline (policy evaluation, E2E encryption, chunking, transport send).
 *
 * Hides: InboundValidator, SendPolicyChain, BroadcastPolicyChain,
 * chunk dispatch coordination, flow emission with error isolation,
 * and the internal dispatch table (13 message types).
 *
 * Transport I/O is the single external dependency, abstracted via
 * [TransportActions].
 */
internal class MeshEngine(
    private val securityEngine: SecurityEngine?,
    private val routingEngine: RoutingEngine,
    private val transferEngine: TransferEngine,
    private val deliveryPipeline: DeliveryPipeline,
    private val pauseManager: PauseManager,
    replayAdvance: () -> ULong = { 0uL },
    compressor: Compressor? = null,
    private val diagnosticSink: DiagnosticSink,
    private val config: MeshLinkConfig,
    private val localPeerId: ByteArray,
    private val rateLimitPolicy: RateLimitPolicy,
    private val routeCoordinator: RouteCoordinator,
    private val transport: TransportActions,
    private val cryptoDispatcher: CoroutineContext = Dispatchers.Default,
) {
    /** Set after construction to break the stateManager ↔ meshEngine init cycle. */
    var emitHealthUpdate: () -> Unit = {}

    private val outboundTracker = OutboundTracker(replayAdvance = replayAdvance)

    private val payloadEnvelope = PayloadEnvelope(
        compressor = if (config.compressionEnabled) compressor else null,
        compressionMinBytes = config.compressionMinBytes,
        compressionEnabled = config.compressionEnabled,
        paddingBlockSize = config.paddingBlockSize,
    )
    // ── Event flows (owned, not injected) ───────────────────────

    private val _messages = MutableSharedFlow<Message>(extraBufferCapacity = 64)
    private val _deliveryConfirmations = MutableSharedFlow<MessageId>(extraBufferCapacity = 64)
    private val _transferFailures = MutableSharedFlow<TransferFailure>(extraBufferCapacity = 64)
    private val _transferProgress = MutableSharedFlow<TransferProgress>(extraBufferCapacity = 64)
    private val _keyChanges = MutableSharedFlow<KeyChangeEvent>(extraBufferCapacity = 64)

    val messages: Flow<Message> = _messages.asSharedFlow()
    val deliveryConfirmations: Flow<MessageId> = _deliveryConfirmations.asSharedFlow()
    val transferFailures: Flow<TransferFailure> = _transferFailures.asSharedFlow()
    val transferProgress: Flow<TransferProgress> = _transferProgress.asSharedFlow()
    val keyChanges: Flow<KeyChangeEvent> = _keyChanges.asSharedFlow()

    fun emitTransferFailure(failure: TransferFailure) {
        _transferFailures.tryEmit(failure)
    }

    // ── Inbound validation ──────────────────────────────────────

    private val validator = InboundValidator(
        securityEngine = securityEngine,
        deliveryPipeline = deliveryPipeline,
        diagnosticSink = diagnosticSink,
        config = config,
        rateLimitPolicy = rateLimitPolicy,
        appIdFilter = AppIdFilter(config.appId),
        localPeerId = localPeerId,
    )

    // ── Outbound policy chains ──────────────────────────────────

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

    private val broadcastPolicyChain = BroadcastPolicyChain(
        bufferCapacity = config.bufferCapacity,
        checkBroadcastRate = { rateLimitPolicy.checkBroadcast() },
        signData = securityEngine?.let { se -> { data: ByteArray -> se.sign(data) } },
        appIdHash = config.appId?.let { AppIdFilter.hash(it) } ?: ByteArray(8),
        localPeerId = localPeerId,
        markAsSeen = { routingEngine.isDuplicate(it) },
    )

    // Pending messages for unreachable destinations are stored in
    // deliveryPipeline.bufferPending() to share TTL sweep, capacity
    // limits, and correlated failure reporting.

    /** Scope reference for launching coroutines from dispatch handlers. */
    private var activeScope: CoroutineScope? = null

    /** Set the active scope for dispatch handler coroutine launches. */
    fun setScope(scope: CoroutineScope?) {
        activeScope = scope
    }

    // ── Safe emit (error isolation) ─────────────────────────────

    private suspend fun <T> safeEmit(flow: MutableSharedFlow<T>, value: T, label: String) {
        try {
            flow.emit(value)
        } catch (e: Exception) {
            diagnosticSink.emit(
                DiagnosticCode.SEND_FAILED,
                Severity.WARN,
            ) { "callback exception in $label: ${e.message}" }
        }
    }

    // ── Inbound dispatch ────────────────────────────────────────

    suspend fun dispatch(fromPeerId: ByteArray, data: ByteArray) {
        if (data.isEmpty()) return

        diagnosticSink.emit(
            DiagnosticCode.TRANSPORT_MODE_CHANGED,
            Severity.INFO,
        ) { "dispatch: ${data.size}B from ${fromPeerId.toKey()}, type=0x${(data[0].toInt() and 0xFF).toString(16)}" }

        val frame = decryptTransportFrame(fromPeerId, data) ?: return
        if (frame.isEmpty()) return

        val preAuthAllowed = frame[0] == WireConstants.TYPE_HANDSHAKE ||
            frame[0] == WireConstants.TYPE_KEEPALIVE ||
            frame[0] == WireConstants.TYPE_ROUTED_MESSAGE ||
            frame[0] == WireConstants.TYPE_BROADCAST ||
            frame[0] == WireConstants.TYPE_ROTATION
        if (securityEngine != null && !preAuthAllowed) {
            if (!securityEngine.isHandshakeComplete(fromPeerId)) {
                diagnosticSink.emit(
                    DiagnosticCode.MALFORMED_DATA,
                    Severity.WARN,
                ) {
                    "pre-handshake message rejected:" +
                        " type=0x${frame[0].toUByte().toString(16)}," +
                        " peer=${fromPeerId.toKey()}"
                }
                return
            }
        }

        // Rate-limit relay-capable messages from unauthenticated peers to
        // bound bandwidth amplification. Authenticated peers are rate-limited
        // downstream by checkRelayRate in handleRoutedMessage/handleBroadcast.
        if (securityEngine != null && !securityEngine.isHandshakeComplete(fromPeerId)) {
            val isRelayCapable = frame[0] == WireConstants.TYPE_ROUTED_MESSAGE ||
                frame[0] == WireConstants.TYPE_BROADCAST
            if (isRelayCapable) {
                val peerKey = fromPeerId.toKey()
                if (!validator.checkRelayRate(peerKey, peerKey)) {
                    diagnosticSink.emit(
                        DiagnosticCode.RATE_LIMIT_HIT,
                        Severity.WARN,
                    ) { "pre-auth relay rate limit exceeded, peer=$peerKey" }
                    return
                }
            }
        }

        try {
            when (frame[0]) {
                WireConstants.TYPE_HANDSHAKE -> handleHandshake(fromPeerId, frame)
                WireConstants.TYPE_CHUNK -> handleChunk(fromPeerId, frame)
                WireConstants.TYPE_CHUNK_ACK -> handleChunkAck(frame)
                WireConstants.TYPE_BROADCAST -> handleBroadcast(fromPeerId, frame)
                WireConstants.TYPE_HELLO -> handleHello(fromPeerId, frame)
                WireConstants.TYPE_UPDATE -> handleUpdate(fromPeerId, frame)
                WireConstants.TYPE_ROUTED_MESSAGE -> handleRoutedMessage(fromPeerId, frame)
                WireConstants.TYPE_DELIVERY_ACK -> handleDeliveryAck(frame)
                WireConstants.TYPE_RESUME_REQUEST -> handleResumeRequest(frame)
                WireConstants.TYPE_KEEPALIVE -> handleKeepalive(fromPeerId, frame)
                WireConstants.TYPE_NACK -> { /* NACK received — no-op for now */ }
                WireConstants.TYPE_ROTATION -> handleRotationAnnouncement(fromPeerId, frame)
                else -> {
                    diagnosticSink.emit(
                        DiagnosticCode.UNKNOWN_MESSAGE_TYPE,
                        Severity.WARN,
                    ) { "type=0x${frame[0].toUByte().toString(16).padStart(2, '0')}, size=${frame.size}" }
                }
            }
        } catch (e: Exception) {
            diagnosticSink.emit(
                DiagnosticCode.MALFORMED_DATA,
                Severity.WARN,
            ) { "type=0x${frame[0].toUByte().toString(16)}, size=${frame.size}, error=${e.message}" }
        }
    }

    // ── Outbound: broadcast ─────────────────────────────────────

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
                    scope.launch { transport.sendFrame(peerId.bytes, decision.encodedFrame) }
                }
                Result.success(MessageId.fromBytes(decision.messageId))
            }
        }
    }

    // ── Outbound: unicast ───────────────────────────────────────

    fun send(
        scope: CoroutineScope,
        recipient: ByteArray,
        payload: ByteArray,
        priority: Byte = 0,
    ): Result<SendResult> {
        return when (val decision = sendPolicyChain.evaluate(recipient, payload.size)) {
            is SendDecision.BufferFull -> {
                val failureId = MessageId.random()
                scope.launch { emitTransferFailure(TransferFailure(failureId, DeliveryOutcome.FAILED_BUFFER_FULL)) }
                Result.failure(IllegalArgumentException("bufferFull"))
            }
            is SendDecision.Loopback -> {
                val messageId = MessageId.random()
                scope.launch { safeEmit(_messages, Message(senderId = recipient, payload = payload), "messages") }
                Result.success(SendResult.Sent(messageId))
            }
            is SendDecision.Paused -> {
                val msgId = MessageId.random()
                pauseManager.queueSend(recipient, payload, messageId = msgId.bytes)
                Result.success(SendResult.Queued(msgId, QueueReason.PAUSED))
            }
            is SendDecision.RateLimited -> {
                diagnosticSink.emit(DiagnosticCode.RATE_LIMIT_HIT, Severity.WARN) { "recipient=${decision.key}" }
                Result.failure(IllegalStateException("Rate limit exceeded"))
            }
            is SendDecision.CircuitBreakerOpen ->
                Result.failure(IllegalStateException("Circuit breaker open — transport circuit tripped"))
            is SendDecision.Routed ->
                doRoutedSend(scope, recipient, payload, decision.nextHopId, priority)
            is SendDecision.Unreachable -> {
                val destKey = recipient.toKey()
                val messageId = MessageId.random()
                deliveryPipeline.bufferPending(
                    destKey,
                    recipient,
                    payload,
                    messageId.bytes,
                    config.pendingMessageCapacity,
                )
                scope.launch { routeCoordinator.broadcastKeepalive() }
                Result.success(SendResult.Queued(messageId, QueueReason.ROUTE_PENDING))
            }
            is SendDecision.MissingPublicKey ->
                Result.failure(IllegalStateException("Recipient public key unknown"))
            is SendDecision.Direct ->
                doDirectSend(scope, recipient, payload, priority)
        }
    }

    // ── Pending message drain ───────────────────────────────────

    fun flushPendingFor(destination: ByteArrayKey, scope: CoroutineScope) {
        val pending = deliveryPipeline.flushPending(destination, config.pendingMessageTtlMillis)
        for (msg in pending) {
            send(scope, msg.recipient, msg.payload)
        }
    }

    // ── Outbound tracking (read-only view for external consumers) ──

    /** Returns the set of all tracked outbound message keys. */
    fun outboundRecipientKeys(): Set<ByteArrayKey> = outboundTracker.allRecipientKeys()

    /** Returns the recipient peer ID for a tracked outbound message, or null. */
    fun outboundRecipient(key: ByteArrayKey): ByteArray? = outboundTracker.recipient(key)

    /**
     * Fail all tracked outbound sends with delivery timeout.
     * Called during stop to clean up in-flight transfers.
     * Returns the number of failures recorded.
     */
    fun failAllOutbound(): Int {
        val keys = outboundTracker.allRecipientKeys()
        var count = 0
        for (key in keys) {
            if (deliveryPipeline.recordFailure(key, DeliveryOutcome.FAILED_DELIVERY_TIMEOUT)) {
                _transferFailures.tryEmit(
                    TransferFailure(MessageId.fromBytes(key.bytes), DeliveryOutcome.FAILED_DELIVERY_TIMEOUT)
                )
                count++
            }
        }
        return count
    }

    /**
     * Sweep stale outbound transfers older than [maxAgeMillis].
     * Cleans up outbound tracker, records next-hop failures, and emits
     * diagnostics for unreliable relays. Returns the number swept.
     */
    fun sweepStaleOutbound(maxAgeMillis: Long): Int {
        val staleKeys = transferEngine.sweepStaleOutbound(maxAgeMillis)
        for (key in staleKeys) {
            outboundTracker.removeRecipient(key)
            outboundTracker.removeNextHop(key)?.let { nextHop ->
                routingEngine.recordNextHopFailure(nextHop)
                if (routingEngine.nextHopFailureRate(nextHop) > NEXTHOP_UNRELIABLE_THRESHOLD &&
                    routingEngine.nextHopFailureCount(nextHop) >= NEXTHOP_MIN_SAMPLES
                ) {
                    diagnosticSink.emit(
                        DiagnosticCode.NEXTHOP_UNRELIABLE,
                        Severity.WARN,
                    ) {
                        "nextHop=$nextHop, failureRate=" +
                            "${((routingEngine.nextHopFailureRate(nextHop) * 100).toInt())}%"
                    }
                }
            }
            if (deliveryPipeline.recordFailure(key, DeliveryOutcome.FAILED_ACK_TIMEOUT)) {
                _transferFailures.tryEmit(
                    TransferFailure(MessageId.fromBytes(key.bytes), DeliveryOutcome.FAILED_ACK_TIMEOUT)
                )
            }
        }
        return staleKeys.size
    }

    /** Clear all outbound tracking state. Called during lifecycle cleanup. */
    fun clearOutbound() {
        outboundTracker.clear()
    }

    // Keep internal visibility for CompressionIntegrationTest
    internal fun wrapPayloadEnvelope(payload: ByteArray): ByteArray = payloadEnvelope.wrap(payload)
    internal fun unwrapPayloadEnvelope(envelope: ByteArray): ByteArray = payloadEnvelope.unwrap(envelope)

    // ── Chunk dispatch ──────────────────────────────────────────

    fun dispatchChunks(
        scope: CoroutineScope,
        recipient: ByteArray,
        chunks: List<ChunkData>,
        messageId: ByteArray,
    ) {
        scope.launch { transport.requestConnectionPriority(recipient, highPriority = true) }
        for (chunk in chunks) {
            val encoded = ChunkCodec.encodeChunk(
                messageId = messageId,
                sequenceNumber = chunk.seqNum.toUShort(),
                totalChunks = chunk.totalChunks.toUShort(),
                payload = chunk.payload,
            )
            scope.launch { transport.sendFrame(recipient, encoded) }
        }
    }

    // ── Internal: inbound handlers ──────────────────────────────

    private fun handleKeepalive(fromPeerId: ByteArray, data: ByteArray) {
        ControlCodec.decodeKeepalive(data)
        routingEngine.presence.peerSeen(fromPeerId.toKey())
    }

    private suspend fun handleHandshake(fromPeerId: ByteArray, data: ByteArray) {
        val se = securityEngine ?: return
        val response = se.handleHandshakeMessage(fromPeerId, data)
        if (response != null) {
            transport.sendFrame(fromPeerId, response)
        }
    }

    private suspend fun handleHello(fromPeerId: ByteArray, data: ByteArray) {
        val hello = RoutingCodec.decodeHello(data)
        val updates = routingEngine.handleHello(
            fromPeerId = fromPeerId.toKey(),
            senderSeqNo = hello.seqNo,
        )
        for (update in updates) {
            transport.sendFrame(fromPeerId, update)
        }
    }

    private suspend fun handleUpdate(fromPeerId: ByteArray, data: ByteArray) {
        val update = RoutingCodec.decodeUpdate(data)
        val destKey = update.destination.toKey()
        val propagatedKey = routingEngine.handleUpdate(
            fromPeerId = fromPeerId.toKey(),
            destination = destKey,
            metric = update.metric,
            seqNo = update.seqNo,
            publicKey = update.publicKey,
        )
        if (propagatedKey != null) {
            securityEngine?.registerPeerKey(destKey, propagatedKey)
        }
    }

    private suspend fun handleChunk(fromPeerId: ByteArray, data: ByteArray) {
        val chunk = ChunkCodec.decodeChunk(data)
        val key = chunk.messageId.toKey()

        val totalChunks = chunk.totalChunks?.toInt()
            ?: transferEngine.getInboundTotalChunks(key)
            ?: run {
                diagnosticSink.emit(
                    DiagnosticCode.MALFORMED_DATA,
                    Severity.WARN,
                    "non-first chunk without prior first chunk",
                )
                return
            }

        val result = transferEngine.onChunkReceived(
            key,
            chunk.sequenceNumber.toInt(),
            totalChunks,
            chunk.payload,
            fromPeerId = fromPeerId.toKey(),
        )

        when (result) {
            is ChunkAcceptResult.Rejected -> {
                diagnosticSink.emit(
                    DiagnosticCode.BUFFER_PRESSURE,
                    Severity.WARN,
                    "inbound session limit reached",
                )
                return
            }
            is ChunkAcceptResult.Ack -> {
                val wireAckSeq = if (result.ackSeq < 0) NO_CONTIGUOUS_ACK else result.ackSeq.toUShort()
                val ack = ChunkCodec.encodeChunkAck(
                    messageId = chunk.messageId,
                    ackSequence = wireAckSeq,
                    sackBitmask = result.sackBitmask,
                )
                transport.sendFrame(fromPeerId, ack)
            }
            is ChunkAcceptResult.MessageComplete -> {
                val wireAckSeq = if (result.ackSeq < 0) NO_CONTIGUOUS_ACK else result.ackSeq.toUShort()
                val ack = ChunkCodec.encodeChunkAck(
                    messageId = chunk.messageId,
                    ackSequence = wireAckSeq,
                    sackBitmask = result.sackBitmask,
                )
                transport.sendFrame(fromPeerId, ack)
                handleReassemblyComplete(fromPeerId, key, result.reassembledPayload)
            }
        }
    }

    private suspend fun handleReassemblyComplete(
        fromPeerId: ByteArray,
        key: ByteArrayKey,
        payload: ByteArray,
    ) {
        if (routingEngine.isDuplicate(key)) return
        val decrypted = withContext(cryptoDispatcher) {
            validator.unsealPayload(payload, "chunk reassembly", fromPeerId.toKey())
        } ?: return
        safeEmit(_messages, Message(senderId = fromPeerId, payload = payloadEnvelope.unwrap(decrypted)), "messages")
    }

    private suspend fun handleChunkAck(data: ByteArray) {
        val ack = ChunkCodec.decodeChunkAck(data)
        val key = ack.messageId.toKey()
        val recipient = outboundTracker.recipient(key)
        val update = transferEngine.onAck(key, ack.ackSequence.toInt(), ack.sackBitmask)
        when (update) {
            is TransferUpdate.Complete -> {
                outboundTracker.removeRecipient(key)
                deliveryPipeline.cancelDeadline(key)
                recipient?.let { r ->
                    transport.requestConnectionPriority(r, highPriority = false)
                }
                emitHealthUpdate()
                safeEmit(
                    _transferProgress,
                    TransferProgress(
                        messageId = MessageId.fromBytes(ack.messageId),
                        chunksAcked = update.ackedCount,
                        totalChunks = update.totalChunks,
                    ),
                    "transferProgress",
                )
                if (deliveryPipeline.recordFailure(key, DeliveryOutcome.CONFIRMED)) {
                    safeEmit(_deliveryConfirmations, MessageId.fromBytes(ack.messageId), "deliveryConfirmations")
                }
            }
            is TransferUpdate.Progress -> {
                safeEmit(
                    _transferProgress,
                    TransferProgress(
                        messageId = MessageId.fromBytes(ack.messageId),
                        chunksAcked = update.ackedCount,
                        totalChunks = update.totalChunks,
                    ),
                    "transferProgress",
                )
                if (recipient != null) {
                    val scope = activeScope ?: return
                    dispatchChunks(
                        scope,
                        recipient,
                        update.chunksToSend,
                        ack.messageId,
                    )
                }
            }
            is TransferUpdate.Unknown -> {
                safeEmit(_deliveryConfirmations, MessageId.fromBytes(ack.messageId), "deliveryConfirmations")
            }
        }
    }

    private suspend fun handleBroadcast(fromPeerId: ByteArray, data: ByteArray) {
        val broadcast = MessagingCodec.decodeBroadcast(data)
        val key = broadcast.messageId.toKey()

        if (!validator.checkAppId(key, broadcast.appIdHash)) {
            diagnosticSink.emit(
                DiagnosticCode.APP_ID_REJECTED,
                Severity.WARN,
                "broadcast rejected: appId hash mismatch",
            )
            return
        }

        val signedData = broadcast.messageId + broadcast.origin + broadcast.appIdHash + broadcast.payload
        if (!validator.validateSignature(broadcast.signature, broadcast.signerPublicKey, signedData)) {
            diagnosticSink.emit(
                DiagnosticCode.MALFORMED_DATA,
                Severity.WARN,
                "broadcast rejected: signature verification failed",
            )
            return
        }

        if (routingEngine.isDuplicate(key)) return

        val originId = broadcast.origin.toKey()
        if (!validator.checkInboundRate(originId)) {
            diagnosticSink.emit(DiagnosticCode.RATE_LIMIT_HIT, Severity.WARN) {
                "broadcast inbound rate limit exceeded, origin=$originId"
            }
            return
        }

        safeEmit(_messages, Message(senderId = broadcast.origin, payload = broadcast.payload), "messages")

        if (broadcast.remainingHops > 0u && !pauseManager.isPaused) {
            val reflooded = MessagingCodec.encodeBroadcast(
                messageId = broadcast.messageId,
                origin = broadcast.origin,
                remainingHops = minOf((broadcast.remainingHops - 1u).toUByte(), config.broadcastTtl),
                appIdHash = broadcast.appIdHash,
                payload = broadcast.payload,
                signature = broadcast.signature,
                signerPublicKey = broadcast.signerPublicKey,
                priority = broadcast.priority,
            )
            val senderId = fromPeerId.toKey()
            for (peerId in routingEngine.presence.allPeerIds()) {
                if (peerId != senderId && validator.checkRelayRate(originId, peerId)) {
                    transport.sendFrame(peerId.bytes, reflooded)
                }
            }
        }
    }

    private suspend fun handleRoutedMessage(fromPeerId: ByteArray, data: ByteArray) {
        val routed = MessagingCodec.decodeRoutedMessage(data)
        val key = routed.messageId.toKey()
        val originId = routed.origin.toKey()

        if (routingEngine.isDuplicate(key)) return
        if (!validator.checkReplay(key, originId, routed.replayCounter)) return
        if (config.visitedListEnabled && !validator.checkLoop(key, routed.visitedList, originId)) return

        if (routed.destination.contentEquals(localPeerId)) {
            if (!validator.checkInboundRate(originId)) return
            val deliveredPayload = withContext(cryptoDispatcher) {
                validator.unsealOrDrop(routed.payload, routed.origin.toKey())
            } ?: return
            safeEmit(
                _messages,
                Message(senderId = routed.origin, payload = payloadEnvelope.unwrap(deliveredPayload)),
                "messages",
            )
            if (config.deliveryAckEnabled) {
                val signed = securityEngine?.sign(routed.messageId + localPeerId)
                val ackFrame = MessagingCodec.encodeDeliveryAck(
                    routed.messageId,
                    localPeerId,
                    signature = signed?.signature ?: ByteArray(0),
                    signerPublicKey = signed?.signerPublicKey ?: ByteArray(0),
                )
                transport.sendFrame(fromPeerId, ackFrame)
            }
            return
        }

        if (!validator.checkHopLimit(key, routed.hopLimit, originId)) return

        val destId = routed.destination.toKey()
        val nextHop = when (val hop = routingEngine.resolveNextHop(destId)) {
            is NextHopResult.Direct -> routed.destination
            is NextHopResult.ViaRoute -> hop.nextHop.bytes
            is NextHopResult.Unreachable -> return
        }
        val neighborId = nextHop.toKey()
        if (!validator.checkRelayRate(originId, neighborId)) return

        deliveryPipeline.recordReversePath(key, fromPeerId)

        val newVisited = if (config.visitedListEnabled) routed.visitedList + listOf(localPeerId) else emptyList()
        val relayed = MessagingCodec.encodeRoutedMessage(
            messageId = routed.messageId,
            origin = routed.origin,
            destination = routed.destination,
            hopLimit = (routed.hopLimit - 1u).toUByte(),
            visitedList = newVisited,
            payload = routed.payload,
            replayCounter = routed.replayCounter,
            priority = routed.priority,
        )

        if (pauseManager.isPaused) {
            pauseManager.queueRelay(nextHop, relayed, routed.priority)
        } else {
            transport.sendFrame(nextHop, relayed)
        }
    }

    private suspend fun handleResumeRequest(data: ByteArray) {
        val request = ControlCodec.decodeResumeRequest(data)
        diagnosticSink.emit(
            DiagnosticCode.TRANSPORT_MODE_CHANGED,
            Severity.INFO,
        ) { "resume_request: messageId=${request.messageId.toHex()}, bytesReceived=${request.bytesReceived}" }
    }

    private suspend fun handleDeliveryAck(data: ByteArray) {
        val ack = MessagingCodec.decodeDeliveryAck(data)
        val key = ack.messageId.toKey()

        val signedData = ack.messageId + ack.recipientId
        if (!validator.validateSignature(ack.signature, ack.signerPublicKey, signedData)) return

        when (val result = deliveryPipeline.processAck(key)) {
            is AckResult.Confirmed -> {
                outboundTracker.removeNextHop(key)?.let { nextHop ->
                    routingEngine.recordNextHopSuccess(nextHop)
                }
                safeEmit(_deliveryConfirmations, MessageId.fromBytes(ack.messageId), "deliveryConfirmations")
            }
            is AckResult.ConfirmedAndRelay -> {
                outboundTracker.removeNextHop(key)?.let { nextHop ->
                    routingEngine.recordNextHopSuccess(nextHop)
                }
                safeEmit(_deliveryConfirmations, MessageId.fromBytes(ack.messageId), "deliveryConfirmations")
                transport.sendFrame(result.relayTo, data)
            }
            is AckResult.Late -> {
                diagnosticSink.emit(
                    DiagnosticCode.LATE_DELIVERY_ACK,
                    Severity.INFO,
                ) { "messageId=$key" }
            }
        }
    }

    private fun handleRotationAnnouncement(fromPeerId: ByteArray, data: ByteArray) {
        val se = securityEngine ?: return
        val msg = RotationAnnouncement.decode(data)
        val peerId = fromPeerId.toKey()
        when (val result = se.handleRotationAnnouncement(peerId, msg)) {
            is RotationResult.Accepted -> _keyChanges.tryEmit(result.event)
            is RotationResult.Rejected -> diagnosticSink.emit(
                DiagnosticCode.MALFORMED_DATA,
                Severity.WARN,
            ) { "rotation announcement signature verification failed from $peerId" }
            is RotationResult.Stale -> diagnosticSink.emit(
                DiagnosticCode.REPLAY_REJECTED,
                Severity.WARN,
            ) { "stale rotation announcement from $peerId" }
            is RotationResult.UnknownPeer -> {}
        }
    }

    private fun decryptTransportFrame(fromPeerId: ByteArray, data: ByteArray): ByteArray? {
        if (securityEngine == null || !securityEngine.hasTransportCipher(fromPeerId)) {
            return data
        }
        val decrypted = securityEngine.transportDecrypt(fromPeerId, data)
        if (decrypted != null) return decrypted
        if (data.isNotEmpty() && data[0] == WireConstants.TYPE_HANDSHAKE) return data
        diagnosticSink.emit(
            DiagnosticCode.DECRYPTION_FAILED,
            Severity.WARN,
        ) { "transport decryption failed, peer=${fromPeerId.toKey()}" }
        return null
    }

    // ── Internal: outbound send methods ─────────────────────────

    @Suppress("UnusedParameter")
    private fun doDirectSend(
        scope: CoroutineScope,
        recipient: ByteArray,
        payload: ByteArray,
        priority: Byte = 0,
    ): Result<SendResult> {
        val messageId = MessageId.random().bytes
        val key = messageId.toKey()
        deliveryPipeline.registerOutbound(scope, key, config.deliveryTimeoutMillis) { expiredKey ->
            emitTransferFailure(
                TransferFailure(MessageId.fromBytes(expiredKey.bytes), DeliveryOutcome.FAILED_DELIVERY_TIMEOUT)
            )
            transferEngine.removeOutbound(expiredKey)
            outboundTracker.removeRecipient(expiredKey)
            outboundTracker.removeNextHop(expiredKey)?.let { nextHop ->
                routingEngine.recordNextHopFailure(nextHop)
            }
        }

        val wirePayload = wrapAndSeal(recipient.toKey(), payload)
        val chunkSize = config.mtu - WireConstants.CHUNK_HEADER_SIZE_FIRST
        val handle = transferEngine.beginSend(key, messageId, wirePayload, chunkSize)
        if (handle == null) {
            // FIND-06: Return a queued result instead of an opaque exception.
            // Under POWER_SAVER the limit is 1, so bursts frequently hit this.
            // C1-FIX: Cancel the delivery deadline registered above — otherwise
            // the live timer emits a spurious TransferFailure for a message that
            // was never actually sent (it was queued).
            deliveryPipeline.cancelDeadline(key)
            return Result.success(
                SendResult.Queued(MessageId.fromBytes(messageId), QueueReason.TRANSFER_LIMIT)
            )
        }
        outboundTracker.registerRecipient(key, recipient)

        emitHealthUpdate()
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
        val encoded = MessagingCodec.encodeRoutedMessage(
            messageId = messageId.bytes,
            origin = localPeerId,
            destination = destination,
            hopLimit = config.maxHops,
            visitedList = if (config.visitedListEnabled) listOf(localPeerId) else emptyList(),
            payload = wirePayload,
            replayCounter = outboundTracker.advanceReplayCounter(),
            priority = priority,
        )
        scope.launch { transport.sendFrame(nextHopId.bytes, encoded) }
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
