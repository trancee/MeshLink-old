package io.meshlink.engine

import io.meshlink.config.MeshLinkConfig
import io.meshlink.crypto.CryptoProvider
import io.meshlink.crypto.HandshakePayload
import io.meshlink.crypto.PersistedReplayGuard
import io.meshlink.crypto.ReplayGuard
import io.meshlink.crypto.SecurityEngine
import io.meshlink.crypto.TrustStore
import io.meshlink.delivery.DeliveryPipeline
import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.diagnostics.MeshEngines
import io.meshlink.diagnostics.MeshStateManager
import io.meshlink.model.PeerEvent
import io.meshlink.peer.PeerLifecycleManager
import io.meshlink.peer.PeerQueryService
import io.meshlink.power.ConnectionLimiter
import io.meshlink.power.PowerManager
import io.meshlink.power.PowerMode
import io.meshlink.routing.RouteCoordinator
import io.meshlink.routing.RoutingEngine
import io.meshlink.storage.SecureStorage
import io.meshlink.transfer.TransferEngine
import io.meshlink.transfer.TransferUpdate
import io.meshlink.transport.BleTransport
import io.meshlink.transport.L2capChannel
import io.meshlink.transport.L2capManager
import io.meshlink.transport.ScanDutyCycleController
import io.meshlink.util.Compressor
import io.meshlink.util.PauseManager
import io.meshlink.util.RateLimitPolicy
import io.meshlink.util.toHex
import io.meshlink.util.toKey
import io.meshlink.wire.AdvertisementCodec
import kotlinx.coroutines.CoroutineScope
import kotlin.coroutines.CoroutineContext

/**
 * Holds all wired engine instances. Created by [createComponents].
 * MeshLink delegates to these components for all mesh operations.
 */
internal class MeshLinkComponents(
    val meshEngine: MeshEngine,
    val peerLifecycleManager: PeerLifecycleManager,
    val stateManager: MeshStateManager,
    val identityManager: IdentityManager,
    val transportSender: TransportSender,
    val routeCoordinator: RouteCoordinator,
    val powerManager: PowerManager,
    val scanDutyCycleController: ScanDutyCycleController,
    val routingEngine: RoutingEngine,
    val securityEngine: SecurityEngine?,
    val diagnosticSink: DiagnosticSink,
    val deliveryPipeline: DeliveryPipeline,
    val pauseManager: PauseManager,
    val rateLimitPolicy: RateLimitPolicy,
    val transferEngine: TransferEngine,
    val peerQueryService: PeerQueryService,
)

/**
 * External dependencies required to create the [MeshLinkComponents] graph.
 *
 * Groups the parameters of [createComponents] into a single data class,
 * eliminating long parameter lists at the composition root boundary.
 */
internal data class MeshLinkDependencies(
    val transport: BleTransport,
    val config: MeshLinkConfig,
    val clock: () -> Long,
    val crypto: CryptoProvider?,
    val trustStore: TrustStore?,
    val secureStorage: SecureStorage?,
    val l2capChannelFactory: (suspend (peerId: ByteArray, psm: Int) -> L2capChannel?)?,
    val cryptoDispatcher: CoroutineContext,
    val safeEmitPeerEvent: suspend (PeerEvent) -> Unit,
)

/**
 * Composition root — creates and wires all MeshLink engine instances.
 *
 * Encapsulates the circular [MeshStateManager] ↔ [MeshEngine]
 * initialization and all inter-engine dependency wiring. MeshLink
 * calls this once and delegates to the returned [MeshLinkComponents].
 */
@Suppress("LongMethod")
internal fun createComponents(
    deps: MeshLinkDependencies,
): MeshLinkComponents {
    val config = deps.config
    val clock = deps.clock
    val transport = deps.transport
    val crypto = deps.crypto
    val secureStorage = deps.secureStorage
    val safeEmitPeerEvent = deps.safeEmitPeerEvent
    val cryptoDispatcher = deps.cryptoDispatcher

    val rateLimitPolicy = RateLimitPolicy(config, clock)

    val powerManager = PowerManager(
        clock = clock,
        thresholds = config.powerModeThresholds,
    )

    val transferEngine = TransferEngine(
        clock = clock,
        maxConcurrentInboundSessions = config.maxConcurrentInboundSessions,
        ackWindowMin = config.ackWindowMin,
        ackWindowMax = config.ackWindowMax,
        maxConcurrentOutbound = if (config.keepaliveIntervalMillis > 0) {
            {
                when (powerManager.currentMode) {
                    PowerMode.PERFORMANCE -> 8
                    PowerMode.BALANCED -> 4
                    PowerMode.POWER_SAVER -> 1
                }
            }
        } else {
            { Int.MAX_VALUE }
        },
    )

    val pauseManager = PauseManager(
        sendQueueCapacity = config.pendingMessageCapacity,
        relayQueueCapacity = config.relayQueueCapacity,
    )

    val routingEngine = RoutingEngine(
        localPeerId = transport.localPeerId.toKey(),
        dedupCapacity = config.dedupCapacity,
        routeCacheTtlMillis = config.routeCacheTtlMillis,
        clock = clock,
    )

    val diagnosticSink = DiagnosticSink(
        bufferCapacity = config.diagnosticBufferCapacity,
        clock = clock,
        enabled = config.diagnosticsEnabled,
    )

    val deliveryPipeline = DeliveryPipeline(
        clock = clock,
        tombstoneWindowMillis = config.tombstoneWindowMillis,
        diagnosticSink = diagnosticSink,
    )

    val l2capManager = L2capManager(
        channelFactory = deps.l2capChannelFactory ?: { _, _ -> null },
        maxRetries = config.l2capRetryAttempts,
    )

    val scanDutyCycleController = ScanDutyCycleController(
        startScan = { transport.startAdvertisingAndScanning() },
        stopScan = { transport.stopAll() },
    )

    val securityEngine: SecurityEngine? = crypto?.let {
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

    val peerQueryService = PeerQueryService(
        routingEngine = routingEngine,
        securityEngine = securityEngine,
    )

    val identityManager = IdentityManager(
        securityEngine = securityEngine,
        crypto = crypto,
        trustMode = config.trustMode,
        secureStorage = secureStorage,
        externalTrustStore = deps.trustStore,
        peerPublicKey = { peerQueryService.peerPublicKey(it) },
    )

    val transportSender = TransportSender(
        bleTransport = transport,
        securityEngine = securityEngine,
        l2capManager = l2capManager,
        rateLimitPolicy = rateLimitPolicy,
        diagnosticSink = diagnosticSink,
        l2capEnabled = config.l2capEnabled,
    )

    val routeCoordinator = RouteCoordinator(
        routingEngine = routingEngine,
        diagnosticSink = diagnosticSink,
        keepaliveIntervalMillis = config.keepaliveIntervalMillis,
        sendFrame = { peerId, frame -> transportSender.sendFrame(peerId, frame) },
        clock = clock,
    )

    val persistedReplayGuard: PersistedReplayGuard? =
        if (secureStorage != null && crypto != null) {
            PersistedReplayGuard(transport.localPeerId.toHex(), secureStorage)
        } else {
            null
        }
    val inMemoryReplayGuard = ReplayGuard()

    val meshEngine = MeshEngine(
        securityEngine = securityEngine,
        routingEngine = routingEngine,
        transferEngine = transferEngine,
        deliveryPipeline = deliveryPipeline,
        pauseManager = pauseManager,
        replayAdvance = persistedReplayGuard?.let { prg -> { prg.advance() } }
            ?: { inMemoryReplayGuard.advance() },
        compressor = if (config.compressionEnabled) Compressor() else null,
        diagnosticSink = diagnosticSink,
        config = config,
        localPeerId = transport.localPeerId,
        rateLimitPolicy = rateLimitPolicy,
        routeCoordinator = routeCoordinator,
        transport = transportSender,
        cryptoDispatcher = cryptoDispatcher,
    )

    val stateManager = MeshStateManager(
        engines = MeshEngines(
            routingEngine = routingEngine,
            transferEngine = transferEngine,
            deliveryPipeline = deliveryPipeline,
            powerManager = powerManager,
            pauseManager = pauseManager,
            securityEngine = securityEngine,
        ),
        config = config,
        diagnosticSink = diagnosticSink,
        clock = clock,
        emitTransferFailure = { meshEngine.emitTransferFailure(it) },
        sweepOutbound = { meshEngine.sweepStaleOutbound(it) },
        clearOutbound = { meshEngine.clearOutbound() },
    )

    // Resolve circular init: meshEngine needs stateManager for health updates
    meshEngine.emitHealthUpdate = {
        stateManager.checkBufferPressure()
        stateManager.emitHealthUpdate()
    }

    val peerLifecycleManager = PeerLifecycleManager(
        routingEngine = routingEngine,
        securityEngine = securityEngine,
        l2capManager = l2capManager,
        diagnosticSink = diagnosticSink,
        config = config,
        localPeerId = transport.localPeerId,
        rateLimitPolicy = { rateLimitPolicy.checkHandshake(it) },
        verifyTrust = if (crypto != null) { id, key -> identityManager.verifyTrust(id, key) } else null,
        connectionLimiter = if (config.keepaliveIntervalMillis > 0) ConnectionLimiter() else null,
        localPowerMode = { powerManager.currentMode.ordinal },
        localKeyHash = { identityManager.localPublicKeyHash().copyOfRange(0, AdvertisementCodec.KEY_HASH_SIZE) },
        localMeshHash = AdvertisementCodec.meshHash(config.appId),
        isPaused = { pauseManager.isPaused },
        transport = transportSender,
        events = object : PeerEventSink {
            override suspend fun emitPeerEvent(event: PeerEvent) = safeEmitPeerEvent(event)
            override fun emitKeyChange(event: io.meshlink.model.KeyChangeEvent) { /* via MeshEngine */ }
            override fun emitHealthUpdate() = stateManager.emitHealthUpdate()
            override suspend fun onNewPeer(peerId: ByteArray, scope: CoroutineScope) {
                val peerKey = peerId.toKey()
                val preExistingTransferKeys = meshEngine.outboundRecipientKeys()
                // Flush pending messages (route-pending messages stored in deliveryPipeline)
                meshEngine.flushPendingFor(peerKey, scope)
                // Resume transfers
                for (key in preExistingTransferKeys) {
                    val info = transferEngine.getOutboundRecipientInfo(key) ?: continue
                    val recipientKey = meshEngine.outboundRecipient(key)?.toKey() ?: continue
                    if (recipientKey == peerKey && !info.isComplete && !info.isFailed) {
                        val update = transferEngine.onAck(key, -1, 0uL)
                        if (update is TransferUpdate.Progress) {
                            meshEngine.dispatchChunks(
                                scope,
                                meshEngine.outboundRecipient(key)!!,
                                update.chunksToSend,
                                info.messageId,
                            )
                        }
                    }
                }
            }
        },
    )

    return MeshLinkComponents(
        meshEngine = meshEngine,
        peerLifecycleManager = peerLifecycleManager,
        stateManager = stateManager,
        identityManager = identityManager,
        transportSender = transportSender,
        routeCoordinator = routeCoordinator,
        powerManager = powerManager,
        scanDutyCycleController = scanDutyCycleController,
        routingEngine = routingEngine,
        securityEngine = securityEngine,
        diagnosticSink = diagnosticSink,
        deliveryPipeline = deliveryPipeline,
        pauseManager = pauseManager,
        rateLimitPolicy = rateLimitPolicy,
        transferEngine = transferEngine,
        peerQueryService = peerQueryService,
    )
}
