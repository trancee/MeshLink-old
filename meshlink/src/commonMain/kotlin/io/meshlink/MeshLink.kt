package io.meshlink

import io.meshlink.config.MeshLinkConfig
import io.meshlink.crypto.CryptoProvider
import io.meshlink.crypto.TrustStore
import io.meshlink.diagnostics.DiagnosticCode
import io.meshlink.diagnostics.DiagnosticEvent
import io.meshlink.diagnostics.MeshHealthSnapshot
import io.meshlink.diagnostics.Severity
import io.meshlink.engine.MeshLinkComponents
import io.meshlink.engine.MeshLinkDependencies
import io.meshlink.engine.createComponents
import io.meshlink.model.KeyChangeEvent
import io.meshlink.model.Message
import io.meshlink.model.MessageId
import io.meshlink.model.PeerDetail
import io.meshlink.model.PeerEvent
import io.meshlink.model.SendResult
import io.meshlink.model.TransferFailure
import io.meshlink.model.TransferProgress
import io.meshlink.power.ModeChangeResult
import io.meshlink.power.PowerMode
import io.meshlink.storage.SecureStorage
import io.meshlink.transport.BleTransport
import io.meshlink.transport.L2capChannel
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.DeliveryOutcome
import io.meshlink.util.PlatformLock
import io.meshlink.util.monotonicMillis
import io.meshlink.util.toBytes
import io.meshlink.util.toKey
import io.meshlink.util.withLock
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Core entry point for MeshLink — a secure BLE mesh networking library.
 *
 * Create an instance by supplying a [BleTransport] and optional [MeshLinkConfig],
 * then call [start] to begin advertising, scanning, and background processing.
 * Collect event flows ([peers], [messages], [deliveryConfirmations]) before starting.
 *
 * Lifecycle: `UNINITIALIZED` → [start] → `RUNNING` ⇄ [pause]/[resume] → [stop] → `STOPPED`.
 *
 * On Apple platforms, use [MeshLinkFactory] for Swift-friendly construction.
 *
 * @param transport Platform-specific BLE transport implementation
 * @param config Mesh behavior configuration (timeouts, limits, encryption)
 * @param coroutineContext Optional context for coroutine dispatching
 * @param clock Monotonic clock source for timestamping (defaults to platform time)
 * @param crypto Optional cryptographic provider for end-to-end encryption
 * @param trustStore Optional key pinning store for identity verification
 * @param cryptoDispatcher Optional dispatcher for CPU-intensive crypto operations
 * @param secureStorage Optional persistent secure storage for keys and state
 * @param l2capChannelFactory Optional factory for L2CAP channel connections
 * @param localL2capPsm Provider for the local L2CAP PSM advertised to peers
 */
class MeshLink(
    private val transport: BleTransport,
    private val config: MeshLinkConfig = MeshLinkConfig(),
    coroutineContext: CoroutineContext = EmptyCoroutineContext,
    private val clock: () -> Long = { monotonicMillis() },
    private val crypto: CryptoProvider? = null,
    private val trustStore: TrustStore? = null,
    cryptoDispatcher: CoroutineContext? = null,
    private val secureStorage: SecureStorage? = null,
    l2capChannelFactory: (suspend (peerId: ByteArray, psm: Int) -> L2capChannel?)? = null,
    private val localL2capPsm: () -> Int = { 0 }
) : MeshLinkApi {

    private val sendLock = PlatformLock()

    companion object {
        /** Maximum time to wait for transport shutdown during [stop]. */
        private const val STOP_TIMEOUT_MILLIS = 5_000L
    }

    private val _peers = MutableSharedFlow<PeerEvent>(replay = 64)

    private suspend fun <T> safeEmit(flow: MutableSharedFlow<T>, value: T, label: String) {
        try {
            flow.emit(value)
        } catch (e: Exception) {
            components.diagnosticSink.emit(
                DiagnosticCode.SEND_FAILED,
                Severity.WARN,
            ) { "callback exception in $label: ${e.message}" }
        }
    }

    private val components: MeshLinkComponents = createComponents(
        MeshLinkDependencies(
            transport = transport,
            config = config,
            clock = clock,
            crypto = crypto,
            trustStore = trustStore,
            secureStorage = secureStorage,
            l2capChannelFactory = l2capChannelFactory,
            cryptoDispatcher = cryptoDispatcher ?: coroutineContext,
            safeEmitPeerEvent = { event -> safeEmit(_peers, event, "peers") },
        )
    )

    override val peers: Flow<PeerEvent> = _peers.asSharedFlow()
    override val messages: Flow<Message> get() = components.meshEngine.messages
    override val deliveryConfirmations: Flow<MessageId> get() = components.meshEngine.deliveryConfirmations
    override val transferFailures: Flow<TransferFailure> get() = components.meshEngine.transferFailures
    override val transferProgress: Flow<TransferProgress> get() = components.meshEngine.transferProgress
    override val keyChanges: Flow<KeyChangeEvent> get() = components.meshEngine.keyChanges
    override val meshHealthFlow: StateFlow<MeshHealthSnapshot> = components.stateManager.meshHealthFlow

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

    @kotlin.concurrent.Volatile
    private var lifecycleState = LifecycleState.UNINITIALIZED
    private var scope: CoroutineScope? = null
    private val baseContext = coroutineContext

    // FIND-07: Guard lifecycle state transitions against concurrent access.
    // @Volatile prevents torn reads but not check-then-act races.
    private val lifecycleLock = PlatformLock()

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

    // ── Public API ──────────────────────────────────────────────

    override val localPublicKey: ByteArray? get() = components.identityManager.localPublicKey

    /** The local L2CAP PSM advertised to peers, or 0 if L2CAP is not available. */
    fun getLocalL2capPsm(): Int = localL2capPsm()
    override fun peerPublicKey(peerIdHex: String): ByteArray? = components.peerQueryService.peerPublicKey(peerIdHex)
    override val broadcastPublicKey: ByteArray? get() = components.identityManager.broadcastPublicKey
    override fun peerDetail(peerIdHex: String): PeerDetail? = components.peerQueryService.peerDetail(peerIdHex)
    override fun allPeerDetails(): List<PeerDetail> = components.peerQueryService.allPeerDetails()

    override fun peerFingerprint(peerIdHex: String): String? = components.identityManager.peerFingerprint(peerIdHex)

    /** Compute the SHA-256 hash of the local public key (for advertisement and peer ID). */
    private fun encodeAdvertisementPayload(): ByteArray = components.identityManager.encodeAdvertisementPayload(
        versionMajor = config.protocolVersion.major,
        versionMinor = config.protocolVersion.minor,
        powerModeOrdinal = components.powerManager.currentMode.ordinal,
        appId = config.appId,
        l2capEnabled = config.l2capEnabled,
        l2capPsm = localL2capPsm(),
    )

    override fun start(): Result<Unit> = lifecycleLock.withLock {
        when (lifecycleState) {
            LifecycleState.RUNNING, LifecycleState.PAUSED -> return Result.success(Unit)
            LifecycleState.TERMINAL -> throw IllegalStateException(
                "MeshLink is in terminal state. Create a new instance."
            )
            LifecycleState.UNINITIALIZED, LifecycleState.STOPPED, LifecycleState.RECOVERABLE -> { /* proceed */ }
        }

        if (config.requireEncryption && crypto == null) {
            // FIND-04: Missing CryptoProvider is a configuration error, not an
            // unrecoverable hardware failure. Use RECOVERABLE (not TERMINAL)
            // so the instance can be retried after providing a CryptoProvider.
            lifecycleState = LifecycleState.RECOVERABLE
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
        config.customPowerMode?.let { components.powerManager.setCustomPowerMode(it) }
        components.securityEngine?.localPublicKey?.let {
            components.routingEngine.registerPublicKey(transport.localPeerId.toKey(), it)
        }

        val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
            components.diagnosticSink.emit(
                DiagnosticCode.SEND_FAILED,
                Severity.ERROR,
            ) { "Uncaught: ${throwable::class.simpleName}" }
        }
        // H1-FIX: Detach from caller's Job hierarchy to prevent inheriting a
        // cancelled parent. SupervisorJob() without a parent ensures the new
        // scope is independent — a cancelled caller context won't silently
        // kill all launched coroutines.
        val newScope = CoroutineScope(
            baseContext.minusKey(kotlinx.coroutines.Job) + SupervisorJob() + exceptionHandler
        )
        scope = newScope
        components.meshEngine.setScope(newScope)

        transport.advertisementServiceData = encodeAdvertisementPayload()
        launchEventCollectors(newScope)

        if (config.keepaliveIntervalMillis > 0) {
            newScope.launch {
                components.routeCoordinator.runKeepaliveLoop { lifecycleState == LifecycleState.RUNNING }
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
                components.meshEngine.dispatch(incoming.peerId, incoming.data)
            }
        }
        // Start scanning: use duty cycling when keepalive is enabled
        // (indicates active power management). When disabled (tests, minimal
        // configs), start scanning directly to avoid infinite delay loops
        // that interfere with test schedulers.
        if (config.keepaliveIntervalMillis > 0) {
            val profile = components.powerManager.profile
            components.scanDutyCycleController.onTimingChanged(profile.scanOnMillis, profile.scanOffMillis)
            components.scanDutyCycleController.start(s)
        } else {
            s.launch { transport.startAdvertisingAndScanning() }
        }
    }

    private suspend fun handleAdvertisement(s: CoroutineScope, peerId: ByteArray, advPayload: ByteArray) {
        components.peerLifecycleManager.onAdvertisement(s, peerId, advPayload)
    }

    private suspend fun handlePeerLost(s: CoroutineScope, peerId: ByteArray) {
        components.peerLifecycleManager.onPeerLost(s, peerId)
    }

    override fun stop() = lifecycleLock.withLock {
        when (lifecycleState) {
            LifecycleState.UNINITIALIZED, LifecycleState.STOPPED, LifecycleState.TERMINAL -> return@withLock
            LifecycleState.RUNNING, LifecycleState.PAUSED, LifecycleState.RECOVERABLE -> { /* proceed */ }
        }
        lifecycleState = LifecycleState.STOPPED
        components.scanDutyCycleController.stop()
        scope?.cancel()
        // Use a dedicated short-lived scope for transport shutdown: the main scope is already
        // cancelled above, so runBlocking is not an option — it blocks the calling thread and
        // causes ANR when stop() is called from the Android main thread. Transport teardown is
        // best-effort; the scope self-cancels once the coroutine completes.
        // baseContext is merged so that test dispatchers override Dispatchers.Default,
        // keeping transport teardown deterministic in coroutine tests.
        val shutdownScope = CoroutineScope(Dispatchers.Default + baseContext + SupervisorJob())
        shutdownScope.launch {
            val completed = withTimeoutOrNull(STOP_TIMEOUT_MILLIS) {
                transport.stopAll()
                true
            }
            if (completed == null) {
                components.diagnosticSink.emit(
                    DiagnosticCode.BLE_STACK_UNRESPONSIVE,
                    Severity.WARN,
                ) { "transport.stopAll() timed out after ${STOP_TIMEOUT_MILLIS}ms" }
            }
            shutdownScope.cancel()
        }
        components.deliveryPipeline.cancelAllDeadlines()
        components.meshEngine.failAllOutbound()
        for (queued in components.pauseManager.drainSendQueue()) {
            val failureId = if (queued.messageId.isNotEmpty()) {
                MessageId.fromBytes(queued.messageId)
            } else {
                MessageId.random()
            }
            components.meshEngine.emitTransferFailure(
                TransferFailure(failureId, DeliveryOutcome.FAILED_DELIVERY_TIMEOUT)
            )
        }
        // H2-FIX: Clear state BEFORE launching shutdown scope, not after.
        // This prevents transport callbacks during stopAll() from accessing
        // already-cleared state. The engine scope is already cancelled above,
        // so no new work can be dispatched into cleared state.
        clearState()
        components.meshEngine.setScope(null)
        scope = null
    }

    override fun rotateIdentity(): Result<Unit> {
        val announcementResult = components.identityManager.rotateIdentity(clock)
        val announcement = announcementResult.getOrElse { return Result.failure(it) }

        // Broadcast to all connected peers
        val s = scope
        if (s != null) {
            for (peerId in components.routingEngine.presence.allPeerIds()) {
                s.launch { components.transportSender.sendFrame(peerId.bytes, announcement) }
            }
        }

        return Result.success(Unit)
    }

    override fun repinKey(peerIdHex: String): Result<Unit> = components.identityManager.repinKey(peerIdHex)

    private fun clearState() {
        components.stateManager.clearAll()
    }

    override fun pause() = lifecycleLock.withLock {
        if (lifecycleState != LifecycleState.RUNNING) return@withLock
        lifecycleState = LifecycleState.PAUSED
        components.pauseManager.pause()
        components.scanDutyCycleController.stop()
        scope?.launch { transport.stopAll() }
    }

    override fun resume() {
        lifecycleLock.withLock {
            if (lifecycleState != LifecycleState.PAUSED) return@withLock
            lifecycleState = LifecycleState.RUNNING
            val snapshot = components.pauseManager.resume()
            transport.advertisementServiceData = encodeAdvertisementPayload()
            val s = scope ?: return
            if (config.keepaliveIntervalMillis > 0) {
                val profile = components.powerManager.profile
                components.scanDutyCycleController.onTimingChanged(profile.scanOnMillis, profile.scanOffMillis)
                components.scanDutyCycleController.start(s)
                // FIND-15: Re-launch the keepalive loop. pause() causes the old
                // keepalive coroutine to exit (isActive() returns false for PAUSED).
                // Without re-launching, no Hello/Update/Keepalive messages are sent
                // and routes expire, silently degrading the mesh.
                s.launch {
                    components.routeCoordinator.runKeepaliveLoop { lifecycleState == LifecycleState.RUNNING }
                }
            } else {
                s.launch { transport.startAdvertisingAndScanning() }
            }
            for (send in snapshot.pendingSends) {
                components.meshEngine.send(s, send.recipient, send.payload)
            }
            for (relay in snapshot.pendingRelays) {
                s.launch { components.transportSender.sendFrame(relay.nextHop, relay.frame) }
            }
        }
    }

    // ── Delegated diagnostics / sweep / health ──────────────────

    override fun meshHealth(): MeshHealthSnapshot = components.stateManager.snapshot()

    @Deprecated(
        "Use diagnosticEvents flow instead",
        replaceWith = ReplaceWith("diagnosticEvents"),
        level = DeprecationLevel.ERROR,
    )
    override fun drainDiagnostics(): List<DiagnosticEvent> {
        val events = mutableListOf<DiagnosticEvent>()
        @Suppress("DEPRECATION_ERROR")
        components.diagnosticSink.drainTo(events)
        return events
    }
    override val diagnosticEvents: Flow<DiagnosticEvent> = components.diagnosticSink.events
    override fun sweep(seenPeers: Set<String>): Set<String> = components.stateManager.sweep(seenPeers)

    override fun addRoute(destination: String, nextHop: String, cost: Double, sequenceNumber: UInt) {
        components.routingEngine.addRoute(
            ByteArrayKey(destination.toBytes()),
            ByteArrayKey(nextHop.toBytes()),
            cost,
            sequenceNumber,
        )
    }

    override fun sweepStaleTransfers(maxAgeMillis: Long): Int =
        components.stateManager.sweepStaleTransfers(maxAgeMillis)
    override fun sweepStaleReassemblies(maxAgeMillis: Long): Int =
        components.stateManager.sweepStaleReassemblies(maxAgeMillis)
    override fun sweepExpiredPendingMessages(): Int = components.stateManager.sweepExpiredPendingMessages()

    override fun updateBattery(batteryPercent: Int, isCharging: Boolean) {
        when (val result = components.powerManager.updateBattery(batteryPercent, isCharging)) {
            is ModeChangeResult.Changed -> {
                updateScanDutyCycle(result.newMode)
                components.stateManager.emitHealthUpdate()
            }
            is ModeChangeResult.Unchanged -> {}
        }
    }

    override fun setCustomPowerMode(mode: PowerMode?) {
        when (val result = components.powerManager.setCustomPowerMode(mode)) {
            is ModeChangeResult.Changed -> {
                updateScanDutyCycle(result.newMode)
                components.stateManager.emitHealthUpdate()
            }
            is ModeChangeResult.Unchanged -> {}
        }
    }

    private fun updateScanDutyCycle(mode: PowerMode) {
        val profile = components.powerManager.profile
        components.scanDutyCycleController.onTimingChanged(profile.scanOnMillis, profile.scanOffMillis)
        // Evict excess connections for the new mode's limit
        val evicted = components.peerLifecycleManager.onPowerModeChanged(mode)
        val s = scope ?: return
        for (peerIdHex in evicted) {
            components.diagnosticSink.emit(
                DiagnosticCode.PEER_PRESENCE_EVICTED,
                Severity.WARN,
            ) { "connection evicted on power mode downgrade: peer=$peerIdHex" }
            s.launch {
                safeEmit(
                    _peers,
                    PeerEvent.Lost(peerIdHex.toBytes()),
                    "peers",
                )
            }
        }
    }

    override fun shedMemoryPressure(): List<String> = components.stateManager.shedMemoryPressure()

    // ── Broadcast / Send ────────────────────────────────────────

    override fun broadcast(payload: ByteArray, maxHops: UByte, priority: Byte): Result<MessageId> {
        checkRunningOrPaused()
        return components.meshEngine.broadcast(requireScope(), payload, maxHops, priority)
    }

    override fun send(recipient: ByteArray, payload: ByteArray, priority: Byte): Result<SendResult> {
        checkRunningOrPaused()
        return sendLock.withLock { components.meshEngine.send(requireScope(), recipient, payload, priority) }
    }

    // Keep internal visibility for CompressionIntegrationTest
    internal fun wrapPayloadEnvelope(payload: ByteArray): ByteArray =
        components.meshEngine.wrapPayloadEnvelope(payload)
    internal fun unwrapPayloadEnvelope(envelope: ByteArray): ByteArray =
        components.meshEngine.unwrapPayloadEnvelope(envelope)

    internal fun sendNack(
        peerId: ByteArray,
        messageId: ByteArray,
        reason: io.meshlink.wire.NackReason = io.meshlink.wire.NackReason.UNKNOWN,
    ) {
        val s = scope ?: return
        components.transportSender.sendNack(s, peerId, messageId, reason)
    }
}
