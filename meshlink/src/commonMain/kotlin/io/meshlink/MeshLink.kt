package io.meshlink

import io.meshlink.config.MeshLinkConfig
import io.meshlink.crypto.CryptoProvider
import io.meshlink.crypto.HandshakePayload
import io.meshlink.crypto.PersistedReplayGuard
import io.meshlink.crypto.PersistedTrustStore
import io.meshlink.crypto.ReplayGuard
import io.meshlink.crypto.SealResult
import io.meshlink.crypto.SecurityEngine
import io.meshlink.crypto.TrustStore
import io.meshlink.crypto.VerifyResult
import io.meshlink.delivery.DeliveryPipeline
import io.meshlink.diagnostics.DiagnosticCode
import io.meshlink.diagnostics.DiagnosticEvent
import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.diagnostics.MeshHealthReporter
import io.meshlink.diagnostics.MeshHealthSnapshot
import io.meshlink.diagnostics.Severity
import io.meshlink.diagnostics.SweepOperations
import io.meshlink.dispatch.DispatchSink
import io.meshlink.dispatch.InboundValidator
import io.meshlink.dispatch.MessageDispatcher
import io.meshlink.dispatch.OutboundTracker
import io.meshlink.model.KeyChangeEvent
import io.meshlink.model.Message
import io.meshlink.model.MessageId
import io.meshlink.model.PeerDetail
import io.meshlink.model.PeerEvent
import io.meshlink.model.QueueReason
import io.meshlink.model.SendResult
import io.meshlink.model.TransferFailure
import io.meshlink.model.TransferProgress
import io.meshlink.peer.PeerConnectionAction
import io.meshlink.peer.PeerConnectionCoordinator
import io.meshlink.peer.PeerQueryService
import io.meshlink.power.ConnectionLimiter
import io.meshlink.power.ModeChangeResult
import io.meshlink.power.PowerCoordinator
import io.meshlink.power.PowerMode
import io.meshlink.power.PowerProfile
import io.meshlink.routing.RouteCoordinator
import io.meshlink.routing.RoutingEngine
import io.meshlink.send.BroadcastDecision
import io.meshlink.send.BroadcastPolicyChain
import io.meshlink.send.SendDecision
import io.meshlink.send.SendPolicyChain
import io.meshlink.storage.SecureStorage
import io.meshlink.transfer.ChunkData
import io.meshlink.transfer.TransferEngine
import io.meshlink.transfer.TransferUpdate
import io.meshlink.transport.BleTransport
import io.meshlink.transport.L2capManager
import io.meshlink.transport.ScanDutyCycleController
import io.meshlink.util.AppIdFilter
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.DeliveryOutcome
import io.meshlink.util.PauseManager
import io.meshlink.util.PayloadEnvelope
import io.meshlink.util.PlatformLock
import io.meshlink.util.RateLimitPolicy
import io.meshlink.util.RateLimitResult
import io.meshlink.util.currentTimeMillis
import io.meshlink.util.toBytes
import io.meshlink.util.toHex
import io.meshlink.util.toKey
import io.meshlink.util.withLock
import io.meshlink.util.zeroize
import io.meshlink.wire.AdvertisementCodec
import io.meshlink.wire.NackReason
import io.meshlink.wire.RotationAnnouncement
import io.meshlink.wire.WireCodec
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

class MeshLink(
    private val transport: BleTransport,
    private val config: MeshLinkConfig = MeshLinkConfig(),
    coroutineContext: CoroutineContext = EmptyCoroutineContext,
    clock: () -> Long = { currentTimeMillis() },
    private val crypto: CryptoProvider? = null,
    private val trustStore: TrustStore? = null,
    cryptoDispatcher: CoroutineContext? = null,
    private val secureStorage: SecureStorage? = null,
) : MeshLinkApi {

    private val clock = clock
    private val effectiveCryptoDispatcher: CoroutineContext = cryptoDispatcher ?: coroutineContext
    private val sendLock = PlatformLock()

    /**
     * Cache of [ByteArrayKey] instances for known peer IDs.
     * Avoids repeated heap allocation of [ByteArrayKey] wrappers in hot
     * paths like [safeSend] (called on every outbound frame).
     */
    private val peerKeyCache = HashMap<Int, ByteArrayKey>(16)

    private val rateLimitPolicy = RateLimitPolicy(config, clock)

    companion object {
        /** Maximum time to wait for transport shutdown during [stop]. */
        private const val STOP_TIMEOUT_MILLIS = 5_000L
    }

    private val _peers = MutableSharedFlow<PeerEvent>(replay = 64)
    private val _messages = MutableSharedFlow<Message>(extraBufferCapacity = 64)
    private val _deliveryConfirmations = MutableSharedFlow<MessageId>(extraBufferCapacity = 64)
    private val _transferFailures = MutableSharedFlow<TransferFailure>(extraBufferCapacity = 64)
    private val _transferProgress = MutableSharedFlow<TransferProgress>(extraBufferCapacity = 64)
    private val _keyChanges = MutableSharedFlow<KeyChangeEvent>(extraBufferCapacity = 64)

    override val peers: Flow<PeerEvent> = _peers.asSharedFlow()
    override val messages: Flow<Message> = _messages.asSharedFlow()
    override val deliveryConfirmations: Flow<MessageId> = _deliveryConfirmations.asSharedFlow()
    override val transferFailures: Flow<TransferFailure> = _transferFailures.asSharedFlow()
    override val transferProgress: Flow<TransferProgress> = _transferProgress.asSharedFlow()
    override val keyChanges: Flow<KeyChangeEvent> = _keyChanges.asSharedFlow()

    // Callback isolation: catch exceptions from downstream collectors to prevent
    // a misbehaving subscriber from crashing the mesh engine.
    private suspend fun <T> safeEmit(flow: MutableSharedFlow<T>, value: T, label: String) {
        try {
            flow.emit(value)
        } catch (e: Exception) {
            diagnosticSink.emit(
                DiagnosticCode.SEND_FAILED,
                Severity.WARN,
                "callback exception in $label: ${e.message}"
            )
        }
    }

    private fun flushPendingMessages(peerId: ByteArrayKey, s: CoroutineScope) {
        val flushed = deliveryPipeline.flushPending(peerId, config.pendingMessageTtlMillis)
        for (msg in flushed) {
            doSend(s, msg.recipient, msg.payload)
        }
    }

    private fun resumeTransfers(peerId: ByteArray, s: CoroutineScope, eligibleKeys: Set<ByteArrayKey>) {
        val peerKey = peerId.toKey()
        for (key in eligibleKeys) {
            val info = transferEngine.getOutboundRecipientInfo(key) ?: continue
            val recipientKey = outboundTracker.recipient(key)?.toKey() ?: continue
            if (recipientKey == peerKey && !info.isComplete && !info.isFailed) {
                val update = transferEngine.onAck(key, -1, 0uL)
                if (update is TransferUpdate.Progress) {
                    dispatchChunks(s, outboundTracker.recipient(key)!!, update.chunksToSend, info.messageId)
                }
            }
        }
    }

    /**
     * Library lifecycle state machine per design §10.
     */
    enum class LifecycleState {
        UNINITIALIZED,
        RUNNING,
        PAUSED,
        STOPPED,
        RECOVERABLE,
        TERMINAL,
    }

    private var lifecycleState = LifecycleState.UNINITIALIZED
    private var scope: CoroutineScope? = null
    private val baseContext = coroutineContext

    val state: LifecycleState get() = lifecycleState

    private fun checkRunningOrPaused() {
        when (lifecycleState) {
            LifecycleState.RUNNING, LifecycleState.PAUSED -> { /* ok */ }
            LifecycleState.TERMINAL ->
                throw IllegalStateException("MeshLink is in terminal state")
            else ->
                throw IllegalStateException("MeshLink not started (state=$lifecycleState)")
        }
    }

    private fun requireScope(): CoroutineScope =
        scope ?: throw IllegalStateException("MeshLink not started (state=$lifecycleState)")

    // ── Internal engines ────────────────────────────────────────

    private val transferEngine = TransferEngine(
        clock = clock,
        maxConcurrentInboundSessions = config.maxConcurrentInboundSessions,
        maxConcurrentOutbound = if (config.keepaliveIntervalMillis > 0) {
            {
                when (powerCoordinator.currentMode) {
                    PowerMode.PERFORMANCE -> 8
                    PowerMode.BALANCED -> 4
                    PowerMode.POWER_SAVER -> 1
                }
            }
        } else {
            { Int.MAX_VALUE }
        },
    )

    private val persistedReplayGuard: PersistedReplayGuard? =
        if (secureStorage != null && crypto != null) {
            PersistedReplayGuard(transport.localPeerId.toHex(), secureStorage)
        } else {
            null
        }

    private val inMemoryReplayGuard = ReplayGuard()

    private val outboundTracker = OutboundTracker(
        replayAdvance = persistedReplayGuard?.let { prg -> { prg.advance() } }
            ?: { inMemoryReplayGuard.advance() },
    )

    private val pauseManager = PauseManager(
        sendQueueCapacity = config.pendingMessageCapacity,
        relayQueueCapacity = config.relayQueueCapacity,
    )

    private val routingEngine = RoutingEngine(
        localPeerId = transport.localPeerId.toKey(),
        dedupCapacity = config.dedupCapacity,
        routeCacheTtlMillis = config.routeCacheTtlMillis,
        clock = clock,
    )

    private val diagnosticSink = DiagnosticSink(
        bufferCapacity = config.diagnosticBufferCapacity,
        clock = clock,
        enabled = config.diagnosticsEnabled,
    )

    private val deliveryPipeline = DeliveryPipeline(
        clock = clock,
        tombstoneWindowMillis = config.tombstoneWindowMillis,
        diagnosticSink = diagnosticSink,
    )

    private val powerCoordinator = PowerCoordinator(
        clock = clock,
        thresholds = config.powerModeThresholds,
    )

    private val appIdFilter = AppIdFilter(config.appId)

    private val l2capManager = L2capManager(
        maxRetries = config.l2capRetryAttempts,
    )

    private val scanDutyCycleController = ScanDutyCycleController(
        startScan = { transport.startAdvertisingAndScanning() },
        stopScan = { transport.stopAll() },
    )

    private val securityEngine: SecurityEngine? = crypto?.let {
        SecurityEngine(
            crypto = it,
            localPeerId = transport.localPeerId,
            handshakePayload = HandshakePayload(
                protocolVersion = ((config.protocolVersion.major shl 8) or config.protocolVersion.minor).toUShort(),
                capabilityFlags = if (config.l2capEnabled) HandshakePayload.CAP_L2CAP else 0u,
                l2capPsm = 0u,
            ).encode(),
            clock = clock,
            diagnosticSink = diagnosticSink,
            redactPeerIds = config.diagnosticRedactPeerIds,
        )
    }

    // ── Extracted helpers ───────────────────────────────────────

    private val payloadEnvelope = PayloadEnvelope(
        compressor = if (config.compressionEnabled) io.meshlink.util.Compressor() else null,
        compressionMinBytes = config.compressionMinBytes,
        compressionEnabled = config.compressionEnabled,
        paddingBlockSize = config.paddingBlockSize,
    )

    private val peerQueryService = PeerQueryService(
        routingEngine = routingEngine,
        securityEngine = securityEngine,
    )

    private val healthReporter = MeshHealthReporter(
        transferEngine = transferEngine,
        routingEngine = routingEngine,
        powerCoordinator = powerCoordinator,
        pauseManager = pauseManager,
        config = config,
        diagnosticSink = diagnosticSink,
        clock = clock,
    )

    override val meshHealthFlow: StateFlow<MeshHealthSnapshot> = healthReporter.meshHealthFlow

    private val sweepOps = SweepOperations(
        routingEngine = routingEngine,
        transferEngine = transferEngine,
        outboundTracker = outboundTracker,
        deliveryPipeline = deliveryPipeline,
        diagnosticSink = diagnosticSink,
        powerCoordinator = powerCoordinator,
        pauseManager = pauseManager,
        config = config,
        transferFailures = _transferFailures,
    )

    // ── Policy chains ───────────────────────────────────────────

    private val sendPolicyChain = SendPolicyChain(
        bufferCapacity = config.bufferCapacity,
        localPeerId = transport.localPeerId,
        isPaused = { pauseManager.isPaused },
        checkSendRate = { rateLimitPolicy.checkSend(it) },
        checkCircuitBreaker = { rateLimitPolicy.checkCircuitBreaker() },
        resolveNextHop = { routingEngine.resolveNextHop(it) },
        peerPublicKey = securityEngine?.let { se -> { recipientId: ByteArrayKey -> se.peerPublicKey(recipientId) } },
    )

    private val broadcastPolicyChain = BroadcastPolicyChain(
        bufferCapacity = config.bufferCapacity,
        checkBroadcastRate = { rateLimitPolicy.checkBroadcast() },
        signData = securityEngine?.let { se -> { data: ByteArray -> se.sign(data) } },
        appIdHash = config.appId?.let { AppIdFilter.hash(it) } ?: ByteArray(8),
        localPeerId = transport.localPeerId,
        markAsSeen = { routingEngine.isDuplicate(it) },
        generateMessageId = { MessageId.random().bytes },
    )

    private val routeCoordinator = RouteCoordinator(
        routingEngine = routingEngine,
        diagnosticSink = diagnosticSink,
        keepaliveIntervalMillis = config.keepaliveIntervalMillis,
        sendFrame = { peerId, frame -> safeSend(peerId, frame) },
        clock = clock,
    )

    private val pendingMessages = mutableMapOf<ByteArrayKey, MutableList<PendingSend>>()

    /** Message queued while waiting for route discovery. */
    private data class PendingSend(
        val recipient: ByteArray,
        val payload: ByteArray,
    )

    private val effectiveTrustStore: Any? = when {
        trustStore != null -> trustStore
        crypto != null && secureStorage != null -> PersistedTrustStore(config.trustMode, secureStorage)
        crypto != null -> TrustStore(config.trustMode)
        else -> null
    }

    /** Verify a peer's trust pin via the effective trust store (in-memory or persisted). */
    private fun verifyTrust(peerId: String, publicKey: ByteArray): VerifyResult = when (val ts = effectiveTrustStore) {
        is PersistedTrustStore -> ts.verify(peerId, publicKey)
        is TrustStore -> ts.verify(peerId, publicKey)
        else -> VerifyResult.FirstSeen
    }

    // ConnectionLimiter is created but only passed to the coordinator
    // when keepalive is enabled (indicating active power management on
    // real hardware). Test configurations with keepaliveIntervalMillis=0
    // run without connection limits.
    private val connectionLimiter: ConnectionLimiter? =
        if (config.keepaliveIntervalMillis > 0) ConnectionLimiter() else null

    private val peerConnectionCoordinator = PeerConnectionCoordinator(
        routingEngine = routingEngine,
        securityEngine = securityEngine,
        rateLimitPolicy = { rateLimitPolicy.checkHandshake(it) },
        verifyTrust = if (crypto != null) ::verifyTrust else null,
        localPeerId = transport.localPeerId,
        protocolVersion = config.protocolVersion,
        isPaused = { pauseManager.isPaused },
        localPowerMode = { powerCoordinator.currentMode.ordinal },
        localKeyHash = { localPublicKeyHash().copyOfRange(0, AdvertisementCodec.KEY_HASH_SIZE) },
        localMeshHash = AdvertisementCodec.meshHash(config.appId),
        connectionLimiter = connectionLimiter,
    )

    private val inboundValidator = InboundValidator(
        securityEngine = securityEngine,
        deliveryPipeline = deliveryPipeline,
        rateLimitPolicy = rateLimitPolicy,
        appIdFilter = appIdFilter,
        diagnosticSink = diagnosticSink,
        localPeerId = transport.localPeerId,
        config = config,
    )

    private val messageDispatcher = MessageDispatcher(
        securityEngine = securityEngine,
        routingEngine = routingEngine,
        transferEngine = transferEngine,
        deliveryPipeline = deliveryPipeline,
        validator = inboundValidator,
        pauseManager = pauseManager,
        diagnosticSink = diagnosticSink,
        localPeerId = transport.localPeerId,
        config = config,
        outboundTracker = outboundTracker,
        sink = MeshLinkDispatchSink(),
        unwrapPayload = payloadEnvelope::unwrap,
        cryptoDispatcher = effectiveCryptoDispatcher,
    )

    // ── Named DispatchSink (was anonymous object) ───────────────

    private inner class MeshLinkDispatchSink : DispatchSink {
        override suspend fun onMessageReceived(senderId: ByteArray, payload: ByteArray) {
            safeEmit(_messages, Message(senderId = senderId, payload = payload), "messages")
        }

        override suspend fun onTransferProgress(messageId: ByteArray, chunksAcked: Int, totalChunks: Int) {
            safeEmit(
                _transferProgress,
                TransferProgress(
                    messageId = MessageId.fromBytes(messageId),
                    chunksAcked = chunksAcked,
                    totalChunks = totalChunks,
                ),
                "transferProgress"
            )
        }

        override suspend fun onDeliveryConfirmed(messageId: ByteArray) {
            val key = messageId.toKey()
            outboundTracker.removeNextHop(key)?.let { nextHop ->
                routingEngine.recordNextHopSuccess(nextHop)
            }
            safeEmit(_deliveryConfirmations, MessageId.fromBytes(messageId), "deliveryConfirmations")
        }

        override fun onKeyChanged(event: KeyChangeEvent) {
            _keyChanges.tryEmit(event)
        }

        override suspend fun sendFrame(peerId: ByteArray, frame: ByteArray) {
            safeSend(peerId, frame)
        }

        override suspend fun dispatchChunks(recipient: ByteArray, chunks: List<ChunkData>, messageId: ByteArray) {
            this@MeshLink.dispatchChunks(scope!!, recipient, chunks, messageId)
        }

        override fun onRouteDiscovered(destination: ByteArrayKey) {
            drainPendingMessages(destination)
        }

        override fun onOutboundComplete(key: ByteArrayKey, messageId: ByteArray) {
            // Request low-priority BLE parameters when transfer completes
            outboundTracker.recipient(key)?.let { recipient ->
                scope?.launch { transport.requestConnectionPriority(recipient, highPriority = false) }
            }
            healthReporter.emitHealthUpdate()
        }
    }

    // ── Public API ──────────────────────────────────────────────

    override val localPublicKey: ByteArray? get() = securityEngine?.localPublicKey
    override fun peerPublicKey(peerIdHex: String): ByteArray? = peerQueryService.peerPublicKey(peerIdHex)
    override val broadcastPublicKey: ByteArray? get() = securityEngine?.localBroadcastPublicKey
    override fun peerDetail(peerIdHex: String): PeerDetail? = peerQueryService.peerDetail(peerIdHex)
    override fun allPeerDetails(): List<PeerDetail> = peerQueryService.allPeerDetails()

    override fun peerFingerprint(peerIdHex: String): String? {
        val localKey = localPublicKey ?: return null
        val peerKey = peerPublicKey(peerIdHex) ?: return null
        val crypto = crypto ?: return null

        // Sort keys so both sides compute the same fingerprint
        val cmp = localKey.zip(peerKey).map { (a, b) -> (a.toInt() and 0xFF) - (b.toInt() and 0xFF) }
            .firstOrNull { it != 0 } ?: 0
        val (first, second) = if (cmp <= 0) localKey to peerKey else peerKey to localKey
        val hash = crypto.sha256(first + second)
        // Convert first 6 bytes to a 12-digit numeric string
        val sb = StringBuilder(12)
        for (i in 0 until 6) {
            val value = hash[i].toInt() and 0xFF
            sb.append((value % 100).toString().padStart(2, '0'))
        }
        return sb.toString()
    }

    private fun encodeAdvertisementPayload(): ByteArray {
        val keyHash = localPublicKeyHash()
        return AdvertisementCodec.encode(
            versionMajor = config.protocolVersion.major,
            versionMinor = config.protocolVersion.minor,
            powerMode = powerCoordinator.currentMode.ordinal,
            publicKeyHash = keyHash,
            meshHash = AdvertisementCodec.meshHash(config.appId),
        )
    }

    override fun start(): Result<Unit> {
        when (lifecycleState) {
            LifecycleState.RUNNING, LifecycleState.PAUSED -> return Result.success(Unit)
            LifecycleState.TERMINAL -> throw IllegalStateException(
                "MeshLink is in terminal state. Create a new instance."
            )
            LifecycleState.UNINITIALIZED, LifecycleState.STOPPED, LifecycleState.RECOVERABLE -> { /* proceed */ }
        }

        if (config.requireEncryption && crypto == null) {
            lifecycleState = LifecycleState.TERMINAL
            return Result.failure(
                IllegalStateException(
                    "CryptoProvider is required when requireEncryption is true. " +
                        "Pass a CryptoProvider to the MeshLink constructor, or set " +
                        "requireEncryption = false if plaintext operation is intentional."
                )
            )
        }

        val violations = config.validate()
        if (violations.isNotEmpty()) {
            lifecycleState = LifecycleState.RECOVERABLE
            return Result.failure(IllegalArgumentException(violations.joinToString("; ")))
        }

        lifecycleState = LifecycleState.RUNNING
        config.customPowerMode?.let { powerCoordinator.setCustomPowerMode(it) }
        securityEngine?.localPublicKey?.let {
            routingEngine.registerPublicKey(transport.localPeerId.toKey(), it)
        }

        val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
            diagnosticSink.emit(
                DiagnosticCode.SEND_FAILED,
                Severity.ERROR,
                "Uncaught: ${throwable::class.simpleName}"
            )
        }
        val newScope = CoroutineScope(baseContext + SupervisorJob() + exceptionHandler)
        scope = newScope

        transport.advertisementServiceData = encodeAdvertisementPayload()
        launchEventCollectors(newScope)

        if (config.keepaliveIntervalMillis > 0) {
            newScope.launch {
                routeCoordinator.runKeepaliveLoop { lifecycleState == LifecycleState.RUNNING }
            }
        }

        return Result.success(Unit)
    }

    /** Launch transport event collection coroutines. */
    private fun launchEventCollectors(s: CoroutineScope) {
        s.launch {
            transport.advertisementEvents.collect { event ->
                handleAdvertisement(s, event.peerId, event.advertisementPayload)
            }
        }
        s.launch {
            transport.peerLostEvents.collect { event ->
                handlePeerLost(s, event.peerId)
            }
        }
        s.launch {
            transport.incomingData.collect { incoming ->
                messageDispatcher.dispatch(incoming.peerId, incoming.data)
            }
        }
        // Start scanning: use duty cycling when keepalive is enabled
        // (indicates active power management). When disabled (tests, minimal
        // configs), start scanning directly to avoid infinite delay loops
        // that interfere with test schedulers.
        if (config.keepaliveIntervalMillis > 0) {
            val profile = PowerProfile.forMode(powerCoordinator.currentMode)
            scanDutyCycleController.onTimingChanged(profile.scanOnMillis, profile.scanOffMillis)
            scanDutyCycleController.start(s)
        } else {
            s.launch { transport.startAdvertisingAndScanning() }
        }
    }

    private suspend fun handleAdvertisement(s: CoroutineScope, peerId: ByteArray, advPayload: ByteArray) {
        when (val action = peerConnectionCoordinator.onAdvertisementReceived(peerId, advPayload)) {
            is PeerConnectionAction.Rejected,
            is PeerConnectionAction.Skipped -> { /* no-op */ }
            is PeerConnectionAction.PeerUpdate -> {
                action.keyChangeEvent?.let { _keyChanges.tryEmit(it) }
                if (action.isNewPeer) {
                    safeEmit(_peers, PeerEvent.Found(action.peerId), "peers")
                    healthReporter.emitHealthUpdate()
                    val peerKey = action.peerId.toKey()
                    securityEngine?.peerPublicKey(peerKey)?.let { pubKey ->
                        routingEngine.registerPublicKey(peerKey, pubKey)
                    }
                    // Try L2CAP upgrade after handshake if both sides support it
                    if (config.l2capEnabled) {
                        tryL2capUpgrade(action.peerId, s)
                    }
                    val preExistingTransferKeys = outboundTracker.allRecipientKeys()
                    flushPendingMessages(peerKey, s)
                    resumeTransfers(action.peerId, s, preExistingTransferKeys)
                }
                if (action.handshakeRateLimited) {
                    diagnosticSink.emit(
                        DiagnosticCode.RATE_LIMIT_HIT,
                        Severity.WARN,
                        "handshake rate limit exceeded, peer=${action.peerId.toHex()}"
                    )
                }
                action.handshakeMessage?.let { safeSend(action.peerId, it) }
            }
            is PeerConnectionAction.Lost -> { /* handled separately */ }
        }
    }

    private suspend fun handlePeerLost(s: CoroutineScope, peerId: ByteArray) {
        val action = peerConnectionCoordinator.onPeerLost(peerId)
        securityEngine?.clearPeer(peerId)
        l2capManager.closeChannel(peerId)
        safeEmit(_peers, PeerEvent.Lost(action.peerId), "peers")
        healthReporter.emitHealthUpdate()
        val lostKey = peerId.toKey()
        val retraction = routingEngine.buildRetraction(lostKey)
        for (connectedId in routingEngine.connectedPeerIds()) {
            if (connectedId != lostKey) {
                s.launch { safeSend(connectedId.bytes, retraction) }
            }
        }
    }

    override fun stop() {
        when (lifecycleState) {
            LifecycleState.UNINITIALIZED, LifecycleState.STOPPED, LifecycleState.TERMINAL -> return
            LifecycleState.RUNNING, LifecycleState.PAUSED, LifecycleState.RECOVERABLE -> { /* proceed */ }
        }
        lifecycleState = LifecycleState.STOPPED
        scanDutyCycleController.stop()
        scope?.cancel()
        runBlocking(Dispatchers.Default) {
            withTimeoutOrNull(STOP_TIMEOUT_MILLIS) { transport.stopAll() }
        }
        deliveryPipeline.cancelAllDeadlines()
        for (key in outboundTracker.allRecipientKeys()) {
            if (deliveryPipeline.recordFailure(key, DeliveryOutcome.FAILED_DELIVERY_TIMEOUT)) {
                _transferFailures.tryEmit(
                    TransferFailure(MessageId.fromBytes(key.bytes), DeliveryOutcome.FAILED_DELIVERY_TIMEOUT)
                )
            }
        }
        for ((_, _) in pauseManager.drainSendQueue()) {
            _transferFailures.tryEmit(
                TransferFailure(MessageId.random(), DeliveryOutcome.FAILED_DELIVERY_TIMEOUT)
            )
        }
        clearState()
        scope = null
    }

    override fun rotateIdentity(): Result<Unit> {
        val se = securityEngine ?: return Result.failure(IllegalStateException("Crypto not enabled"))
        val c = crypto ?: return Result.failure(IllegalStateException("Crypto not enabled"))

        val rotation = se.rotateIdentity()

        // Build and broadcast the rotation announcement (signed with OLD Ed25519 key)
        val timestampMillis = clock().toULong()
        val signable = RotationAnnouncement.buildSignablePayload(
            oldX25519Key = rotation.oldX25519PublicKey,
            newX25519Key = rotation.newX25519PublicKey,
            oldEd25519Key = rotation.oldEd25519PublicKey,
            newEd25519Key = rotation.newEd25519PublicKey,
            timestampMillis = timestampMillis,
        )
        val signature = c.sign(rotation.oldEd25519PrivateKey, signable)

        // Security: zeroize old Ed25519 private key after signing
        zeroize(rotation.oldEd25519PrivateKey)

        val announcement = RotationAnnouncement.encode(
            oldX25519Key = rotation.oldX25519PublicKey,
            newX25519Key = rotation.newX25519PublicKey,
            oldEd25519Key = rotation.oldEd25519PublicKey,
            newEd25519Key = rotation.newEd25519PublicKey,
            timestampMillis = timestampMillis,
            signature = signature,
        )

        // Broadcast to all connected peers
        val s = scope
        if (s != null) {
            for (peerId in routingEngine.allPeerIds()) {
                s.launch { safeSend(peerId.bytes, announcement) }
            }
        }

        return Result.success(Unit)
    }

    override fun repinKey(peerIdHex: String): Result<Unit> {
        val ts = effectiveTrustStore
            ?: return Result.failure(IllegalStateException("Crypto not enabled — no trust store"))
        val publicKey = peerPublicKey(peerIdHex)
            ?: return Result.failure(IllegalStateException("Unknown peer: $peerIdHex"))
        when (ts) {
            is PersistedTrustStore -> ts.repin(peerIdHex, publicKey)
            is TrustStore -> ts.repin(peerIdHex, publicKey)
            else -> return Result.failure(IllegalStateException("No trust store"))
        }
        return Result.success(Unit)
    }

    private fun clearState() {
        transferEngine.clearAll()
        outboundTracker.clear()
        routingEngine.clear()
        pauseManager.clear()
        deliveryPipeline.clear()
        securityEngine?.clear()
        healthReporter.resetThrottle()
        peerKeyCache.clear()
    }

    override fun pause() {
        if (lifecycleState != LifecycleState.RUNNING) return
        lifecycleState = LifecycleState.PAUSED
        pauseManager.pause()
        scanDutyCycleController.stop()
        scope?.launch { transport.stopAll() }
    }

    override fun resume() {
        if (lifecycleState != LifecycleState.PAUSED) return
        lifecycleState = LifecycleState.RUNNING
        val snapshot = pauseManager.resume()
        transport.advertisementServiceData = encodeAdvertisementPayload()
        val s = scope ?: return
        if (config.keepaliveIntervalMillis > 0) {
            val profile = PowerProfile.forMode(powerCoordinator.currentMode)
            scanDutyCycleController.onTimingChanged(profile.scanOnMillis, profile.scanOffMillis)
            scanDutyCycleController.start(s)
        } else {
            s.launch { transport.startAdvertisingAndScanning() }
        }
        for ((recipient, payload) in snapshot.pendingSends) {
            doSend(s, recipient, payload)
        }
        for (relay in snapshot.pendingRelays) {
            s.launch { safeSend(relay.nextHop, relay.frame) }
        }
    }

    // ── Delegated diagnostics / sweep / health ──────────────────

    override fun meshHealth(): MeshHealthSnapshot = healthReporter.snapshot()
    override fun drainDiagnostics(): List<DiagnosticEvent> {
        val events = mutableListOf<DiagnosticEvent>()
        @Suppress("DEPRECATION")
        diagnosticSink.drainTo(events)
        return events
    }
    override val diagnosticEvents: Flow<DiagnosticEvent> = diagnosticSink.events
    override fun sweep(seenPeers: Set<String>): Set<String> = sweepOps.sweep(seenPeers)

    override fun addRoute(destination: String, nextHop: String, cost: Double, sequenceNumber: UInt) {
        routingEngine.addRoute(
            ByteArrayKey(destination.toBytes()),
            ByteArrayKey(nextHop.toBytes()),
            cost,
            sequenceNumber,
        )
    }

    override fun sweepStaleTransfers(maxAgeMillis: Long): Int = sweepOps.sweepStaleTransfers(maxAgeMillis)
    override fun sweepStaleReassemblies(maxAgeMillis: Long): Int = sweepOps.sweepStaleReassemblies(maxAgeMillis)
    override fun sweepExpiredPendingMessages(): Int = sweepOps.sweepExpiredPendingMessages()

    override fun updateBattery(batteryPercent: Int, isCharging: Boolean) {
        when (val result = powerCoordinator.updateBattery(batteryPercent, isCharging)) {
            is ModeChangeResult.Changed -> {
                updateScanDutyCycle(result.newMode)
                healthReporter.emitHealthUpdate()
            }
            is ModeChangeResult.Unchanged -> {}
        }
    }

    override fun setCustomPowerMode(mode: PowerMode?) {
        when (val result = powerCoordinator.setCustomPowerMode(mode)) {
            is ModeChangeResult.Changed -> {
                updateScanDutyCycle(result.newMode)
                healthReporter.emitHealthUpdate()
            }
            is ModeChangeResult.Unchanged -> {}
        }
    }

    private fun updateScanDutyCycle(mode: PowerMode) {
        val profile = PowerProfile.forMode(mode)
        scanDutyCycleController.onTimingChanged(profile.scanOnMillis, profile.scanOffMillis)
        // Evict excess connections for the new mode's limit
        val evicted = peerConnectionCoordinator.onPowerModeChanged(mode)
        val s = scope ?: return
        for (peerIdHex in evicted) {
            diagnosticSink.emit(
                DiagnosticCode.PEER_PRESENCE_EVICTED,
                Severity.WARN,
                "connection evicted on power mode downgrade: peer=$peerIdHex",
            )
            s.launch {
                safeEmit(
                    _peers,
                    PeerEvent.Lost(peerIdHex.toBytes()),
                    "peers",
                )
            }
        }
    }

    override fun shedMemoryPressure(): List<String> = sweepOps.shedMemoryPressure()

    // ── Broadcast / Send ────────────────────────────────────────

    override fun broadcast(payload: ByteArray, maxHops: UByte, priority: Byte): Result<MessageId> {
        checkRunningOrPaused()
        val s = requireScope()
        val effectiveHops = minOf(maxHops, config.broadcastTtl)
        return when (val decision = broadcastPolicyChain.evaluate(payload, effectiveHops, priority)) {
            is BroadcastDecision.BufferFull ->
                Result.failure(IllegalArgumentException("bufferFull"))
            is BroadcastDecision.RateLimited -> {
                diagnosticSink.emit(DiagnosticCode.RATE_LIMIT_HIT, Severity.WARN, "broadcast rate limit exceeded")
                Result.failure(IllegalStateException("Broadcast rate limit exceeded"))
            }
            is BroadcastDecision.Proceed -> {
                for (peerId in routingEngine.allPeerIds()) {
                    s.launch { safeSend(peerId.bytes, decision.encodedFrame) }
                }
                Result.success(MessageId.fromBytes(decision.messageId))
            }
        }
    }

    override fun send(recipient: ByteArray, payload: ByteArray, priority: Byte): Result<SendResult> {
        checkRunningOrPaused()
        return sendLock.withLock { sendInternal(recipient, payload, priority) }
    }

    private fun sendInternal(recipient: ByteArray, payload: ByteArray, priority: Byte = 0): Result<SendResult> {
        val s = requireScope()
        return when (val decision = sendPolicyChain.evaluate(recipient, payload.size)) {
            is SendDecision.BufferFull -> {
                val failureId = MessageId.random()
                s.launch {
                    _transferFailures.emit(TransferFailure(failureId, DeliveryOutcome.FAILED_BUFFER_FULL))
                }
                Result.failure(IllegalArgumentException("bufferFull"))
            }
            is SendDecision.Loopback -> {
                val messageId = MessageId.random()
                s.launch { safeEmit(_messages, Message(senderId = recipient, payload = payload), "messages") }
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
                doRoutedSend(s, recipient, payload, decision.nextHopId, priority)
            is SendDecision.Unreachable -> {
                val destKey = recipient.toKey()
                val pending = pendingMessages.getOrPut(destKey) { mutableListOf() }
                pending.add(PendingSend(recipient, payload))
                s.launch { routeCoordinator.broadcastKeepalive() }
                Result.success(SendResult.Queued(MessageId.random(), QueueReason.ROUTE_PENDING))
            }
            is SendDecision.MissingPublicKey ->
                Result.failure(IllegalStateException("Recipient public key unknown"))
            is SendDecision.Direct ->
                doSend(s, recipient, payload, priority)
        }
    }

    /** Wrap payload in compression envelope and E2E encrypt if crypto is available. */
    private fun wrapAndSeal(recipientId: ByteArrayKey, payload: ByteArray): ByteArray {
        val envelopedPayload = payloadEnvelope.wrap(payload)
        return when (val sr = securityEngine?.seal(recipientId, envelopedPayload)) {
            is SealResult.Sealed -> sr.ciphertext
            else -> envelopedPayload
        }
    }

    /** Compute the SHA-256 hash of the local public key (for advertisement and peer ID). */
    private fun localPublicKeyHash(): ByteArray =
        securityEngine?.let { se -> crypto?.sha256(se.localPublicKey) } ?: ByteArray(AdvertisementCodec.KEY_HASH_SIZE)

    @Suppress("UNUSED_PARAMETER")
    private fun doSend(
        s: CoroutineScope,
        recipient: ByteArray,
        payload: ByteArray,
        priority: Byte = 0,
    ): Result<SendResult> {
        val messageId = MessageId.random().bytes
        val key = messageId.toKey()
        deliveryPipeline.registerOutbound(s, key, config.deliveryTimeoutMillis) { expiredKey ->
            _transferFailures.tryEmit(
                TransferFailure(MessageId.fromBytes(expiredKey.bytes), DeliveryOutcome.FAILED_DELIVERY_TIMEOUT)
            )
            transferEngine.removeOutbound(expiredKey)
            outboundTracker.removeRecipient(expiredKey)
            outboundTracker.removeNextHop(expiredKey)?.let { nextHop ->
                routingEngine.recordNextHopFailure(nextHop)
            }
        }

        val recipientId = recipient.toKey()
        val wirePayload = wrapAndSeal(recipientId, payload)

        val chunkSize = config.mtu - WireCodec.CHUNK_HEADER_SIZE_FIRST
        val handle = transferEngine.beginSend(key, messageId, wirePayload, chunkSize)
        if (handle == null) {
            return Result.failure(IllegalStateException("Concurrent transfer limit exceeded"))
        }
        outboundTracker.registerRecipient(key, recipient)

        healthReporter.checkBufferPressure()
        dispatchChunks(s, recipient, handle.chunks, messageId)

        return Result.success(SendResult.Sent(MessageId.fromBytes(messageId)))
    }

    private fun doRoutedSend(
        s: CoroutineScope,
        destination: ByteArray,
        payload: ByteArray,
        nextHopId: ByteArrayKey,
        priority: Byte = 0,
    ): Result<SendResult> {
        val messageId = MessageId.random()
        val key = messageId.bytes.toKey()
        outboundTracker.registerNextHop(key, nextHopId)

        val recipientId = destination.toKey()
        val wirePayload = wrapAndSeal(recipientId, payload)

        val encoded = WireCodec.encodeRoutedMessage(
            messageId = messageId.bytes,
            origin = transport.localPeerId,
            destination = destination,
            hopLimit = config.maxHops,
            visitedList = if (config.visitedListEnabled) listOf(transport.localPeerId) else emptyList(),
            payload = wirePayload,
            replayCounter = outboundTracker.advanceReplayCounter(),
            priority = priority,
        )
        s.launch { safeSend(nextHopId.bytes, encoded) }
        return Result.success(SendResult.Sent(messageId))
    }

    // Keep internal visibility for CompressionIntegrationTest
    internal fun wrapPayloadEnvelope(payload: ByteArray): ByteArray = payloadEnvelope.wrap(payload)
    internal fun unwrapPayloadEnvelope(envelope: ByteArray): ByteArray = payloadEnvelope.unwrap(envelope)

    private fun dispatchChunks(s: CoroutineScope, recipient: ByteArray, chunks: List<ChunkData>, messageId: ByteArray) {
        // Request high-priority BLE connection parameters for active transfer
        s.launch { transport.requestConnectionPriority(recipient, highPriority = true) }
        for (chunk in chunks) {
            val encoded = WireCodec.encodeChunk(
                messageId = messageId,
                sequenceNumber = chunk.seqNum.toUShort(),
                totalChunks = chunk.totalChunks.toUShort(),
                payload = chunk.payload,
            )
            s.launch { safeSend(recipient, encoded) }
        }
    }

    /** Return a cached [ByteArrayKey] for [peerId], avoiding allocation on hot paths. */
    private fun cachedKey(peerId: ByteArray): ByteArrayKey {
        val hash = peerId.contentHashCode()
        return peerKeyCache.getOrPut(hash) { peerId.toKey() }
    }

    private suspend fun safeSend(peerId: ByteArray, data: ByteArray) {
        if (rateLimitPolicy.checkNeighborAggregate(cachedKey(peerId)) is RateLimitResult.Limited) {
            diagnosticSink.emit(
                DiagnosticCode.RATE_LIMIT_HIT,
                Severity.WARN,
                "neighbor aggregate limit exceeded, peer=${peerId.toHex()}"
            )
            return
        }
        // Hop-by-hop Noise XX transport encryption: encrypt the frame
        // if a transport cipher is installed for this peer.
        // Handshake messages (type 0x00) are NOT encrypted — they are
        // part of the Noise XX handshake itself.
        val isHandshake = data.isNotEmpty() && data[0] == WireCodec.TYPE_HANDSHAKE
        val frame = if (!isHandshake) {
            securityEngine?.transportEncrypt(peerId, data) ?: data
        } else {
            data
        }
        try {
            // Prefer L2CAP channel when available (higher throughput)
            val l2cap = if (config.l2capEnabled) l2capManager.getChannel(peerId) else null
            if (l2cap != null && l2cap.isOpen) {
                l2cap.write(frame)
            } else {
                transport.sendToPeer(peerId, frame)
            }
        } catch (e: Exception) {
            rateLimitPolicy.recordTransportFailure()
            diagnosticSink.emit(
                DiagnosticCode.SEND_FAILED,
                Severity.WARN,
                "peer=${peerId.toHex()}, error=${e.message}"
            )
        }
    }

    internal fun sendNack(
        peerId: ByteArray,
        messageId: ByteArray,
        reason: NackReason = NackReason.UNKNOWN,
    ) {
        val peerKey = peerId.toKey()
        if (rateLimitPolicy.checkNack(peerKey) is RateLimitResult.Limited) {
            diagnosticSink.emit(
                DiagnosticCode.RATE_LIMIT_HIT,
                Severity.WARN,
                "NACK rate limit exceeded, peer=$peerKey"
            )
            return
        }
        val frame = WireCodec.encodeNack(messageId, reason)
        scope?.launch { safeSend(peerId, frame) }
    }

    /**
     * Attempt L2CAP channel upgrade after handshake completes.
     *
     * Checks the peer's HandshakePayload for L2CAP capability and PSM.
     * If both sides support L2CAP, opens a channel via [L2capManager].
     */
    private fun tryL2capUpgrade(peerId: ByteArray, s: CoroutineScope) {
        val se = securityEngine ?: return
        val peerPayload = se.peerHandshakePayload(peerId) ?: return

        val peerSupportsL2cap = (peerPayload.capabilityFlags and HandshakePayload.CAP_L2CAP) != 0u.toUByte()
        if (!peerSupportsL2cap || peerPayload.l2capPsm == 0u.toUShort()) return

        s.launch {
            val channel = l2capManager.openChannel(peerId)
            if (channel != null) {
                diagnosticSink.emit(
                    DiagnosticCode.TRANSPORT_MODE_CHANGED,
                    Severity.INFO,
                    "L2CAP channel opened to peer=${peerId.toHex()}, psm=${channel.psm}",
                )
                // Collect incoming L2CAP data and feed to the message dispatcher
                launch {
                    channel.incoming.collect { data ->
                        messageDispatcher.dispatch(peerId, data)
                    }
                }
            }
        }
    }

    private fun drainPendingMessages(destination: ByteArrayKey) {
        val pending = pendingMessages.remove(destination) ?: return
        val s = scope ?: return
        for (msg in pending) {
            s.launch { doSend(s, msg.recipient, msg.payload) }
        }
    }
}
