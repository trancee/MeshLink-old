package io.meshlink.peer

import io.meshlink.config.MeshLinkConfig
import io.meshlink.crypto.HandshakePayload
import io.meshlink.crypto.SecurityEngine
import io.meshlink.crypto.VerifyResult
import io.meshlink.diagnostics.DiagnosticCode
import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.diagnostics.Severity
import io.meshlink.engine.PeerEventSink
import io.meshlink.engine.TransportActions
import io.meshlink.model.KeyChangeEvent
import io.meshlink.model.PeerEvent
import io.meshlink.power.ConnectionLimiter
import io.meshlink.power.PowerMode
import io.meshlink.protocol.ProtocolVersion
import io.meshlink.routing.PresenceState
import io.meshlink.routing.RoutingEngine
import io.meshlink.transport.L2capManager
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.RateLimitResult
import io.meshlink.util.toHex
import io.meshlink.util.toKey
import io.meshlink.wire.AdvertisementCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Owns the full peer lifecycle: advertisement → handshake → connection →
 * key registration → L2CAP upgrade → disconnect → retraction.
 *
 * Absorbs the former [PeerConnectionCoordinator] and the post-action
 * orchestration that lived in MeshLink.handleAdvertisement / handlePeerLost.
 */
internal class PeerLifecycleManager(
    private val routingEngine: RoutingEngine,
    private val securityEngine: SecurityEngine?,
    private val l2capManager: L2capManager,
    private val diagnosticSink: DiagnosticSink,
    private val config: MeshLinkConfig,
    private val localPeerId: ByteArray,
    private val rateLimitPolicy: (ByteArrayKey) -> RateLimitResult,
    private val verifyTrust: ((String, ByteArray) -> VerifyResult)?,
    private val connectionLimiter: ConnectionLimiter?,
    private val localPowerMode: () -> Int = { 0 },
    private val localKeyHash: () -> ByteArray = { ByteArray(0) },
    private val localMeshHash: UByte = 0u,
    private val isPaused: () -> Boolean = { false },
    private val transport: TransportActions,
    private val events: PeerEventSink,
) {

    private val protocolVersion = config.protocolVersion

    // ── Advertisement handling ───────────────────────────────────

    suspend fun onAdvertisement(
        scope: CoroutineScope,
        peerId: ByteArray,
        advertisementPayload: ByteArray,
    ) {
        val action = evaluateAdvertisement(peerId, advertisementPayload)
        when (action) {
            is PeerAction.Rejected,
            is PeerAction.Skipped -> { /* no-op */ }
            is PeerAction.Accepted -> {
                action.keyChangeEvent?.let { events.emitKeyChange(it) }
                if (action.isNewPeer) {
                    events.emitPeerEvent(PeerEvent.Found(action.peerId))
                    events.emitHealthUpdate()
                    val peerKey = action.peerId.toKey()
                    securityEngine?.peerPublicKey(peerKey)?.let { pubKey ->
                        routingEngine.registerPublicKey(peerKey, pubKey)
                    }
                    if (config.l2capEnabled && action.advertisedPsm > 0) {
                        tryL2capFromAdvertisement(action.peerId, action.advertisedPsm, scope)
                    } else if (config.l2capEnabled) {
                        tryL2capUpgrade(action.peerId, scope)
                    }
                    events.onNewPeer(action.peerId, scope)
                }
                if (action.handshakeRateLimited) {
                    diagnosticSink.emit(
                        DiagnosticCode.RATE_LIMIT_HIT,
                        Severity.WARN,
                    ) { "handshake rate limit exceeded, peer=${action.peerId.toHex()}" }
                }
                action.handshakeMessage?.let { scope.launch { transport.sendFrame(action.peerId, it) } }
            }
        }
    }

    // ── Peer lost ───────────────────────────────────────────────

    suspend fun onPeerLost(scope: CoroutineScope, peerId: ByteArray) {
        connectionLimiter?.remove(peerId.toKey().toString())
        routingEngine.presence.markDisconnected(peerId.toKey())
        securityEngine?.clearPeer(peerId)
        l2capManager.closeChannel(peerId)
        events.emitPeerEvent(PeerEvent.Lost(peerId))
        events.emitHealthUpdate()
        val lostKey = peerId.toKey()
        val retraction = routingEngine.buildRetraction(lostKey)
        for (connectedId in routingEngine.presence.connectedPeerIds()) {
            if (connectedId != lostKey) {
                scope.launch { transport.sendFrame(connectedId.bytes, retraction) }
            }
        }
    }

    // ── Power mode ──────────────────────────────────────────────

    fun onPowerModeChanged(mode: PowerMode): List<String> =
        connectionLimiter?.setMode(mode) ?: emptyList()

    // ── Queries (delegated) ─────────────────────────────────────

    fun isHandshakeComplete(peerId: ByteArray): Boolean =
        securityEngine?.isHandshakeComplete(peerId) ?: false

    // ── Internal ────────────────────────────────────────────────

    private fun evaluateAdvertisement(
        peerId: ByteArray,
        advertisementPayload: ByteArray,
    ): PeerAction {
        if (isPaused()) return PeerAction.Skipped
        var remotePowerMode = POWER_MODE_UNKNOWN
        var remoteKeyHash: ByteArray? = null
        var remotePsm = 0

        if (advertisementPayload.size >= AdvertisementCodec.SIZE) {
            val adv = AdvertisementCodec.decode(advertisementPayload)
            val remoteVersion = ProtocolVersion(adv.versionMajor, adv.versionMinor)
            if (protocolVersion.negotiate(remoteVersion) == null) {
                return PeerAction.Rejected
            }
            if (localMeshHash != 0u.toUByte() && adv.meshHash != 0u.toUByte() &&
                localMeshHash != adv.meshHash
            ) {
                return PeerAction.Skipped
            }
            remotePowerMode = adv.powerMode
            remoteKeyHash = adv.keyHash
            remotePsm = adv.l2capPsm
        }

        val peerKey = peerId.toKey()
        val isNewPeer = routingEngine.presence.state(peerKey) != PresenceState.CONNECTED

        if (isNewPeer && connectionLimiter != null) {
            if (!connectionLimiter.tryAdd(peerKey.toString())) {
                return PeerAction.Skipped
            }
        }

        routingEngine.presence.peerSeen(peerKey)

        var handshakeMessage: ByteArray? = null
        var handshakeRateLimited = false

        if (securityEngine != null && !securityEngine.isHandshakeComplete(peerId)) {
            if (!securityEngine.isHandshakeInProgress(peerId)) {
                val isPinned = verifyTrust?.let { verify ->
                    val key = securityEngine.peerPublicKey(peerKey)
                    key != null && verify(peerKey.toString(), key) is VerifyResult.Trusted
                } ?: false

                if (!isPinned && rateLimitPolicy(peerKey) is RateLimitResult.Limited) {
                    handshakeRateLimited = true
                } else if (!shouldInitiate(
                        localPowerMode = localPowerMode(),
                        remotePowerMode = remotePowerMode,
                        localKeyHash = localKeyHash(),
                        remoteKeyHash = remoteKeyHash,
                        localPeerId = localPeerId,
                        remotePeerId = peerId,
                    )
                ) {
                    // Remote peer wins the tiebreak and will initiate the handshake.
                    // We wait rather than both sides initiating simultaneously.
                } else {
                    handshakeMessage = securityEngine.initiateHandshake(peerId)
                }
            }
        }

        return PeerAction.Accepted(
            peerId = peerId,
            isNewPeer = isNewPeer,
            keyChangeEvent = null,
            handshakeMessage = handshakeMessage,
            handshakeRateLimited = handshakeRateLimited,
            advertisedPsm = remotePsm,
        )
    }

    private fun tryL2capFromAdvertisement(peerId: ByteArray, psm: Int, s: CoroutineScope) {
        s.launch {
            diagnosticSink.emit(
                DiagnosticCode.TRANSPORT_MODE_CHANGED,
                Severity.INFO,
            ) { "L2CAP attempting connection from advertisement PSM=$psm, peer=${peerId.toHex()}" }
            val channel = l2capManager.openChannel(peerId, psm)
            if (channel != null) {
                diagnosticSink.emit(
                    DiagnosticCode.TRANSPORT_MODE_CHANGED,
                    Severity.INFO,
                ) { "L2CAP channel opened from advertisement PSM=$psm, peer=${peerId.toHex()}" }
            } else {
                diagnosticSink.emit(
                    DiagnosticCode.L2CAP_FALLBACK,
                    Severity.WARN,
                ) { "L2CAP connection failed from advertisement PSM=$psm, peer=${peerId.toHex()}" }
            }
        }
    }

    private fun tryL2capUpgrade(peerId: ByteArray, s: CoroutineScope) {
        val se = securityEngine ?: return
        val peerPayload = se.peerHandshakePayload(peerId) ?: return
        val peerSupportsL2cap = (peerPayload.capabilityFlags and HandshakePayload.CAP_L2CAP) != 0u.toUByte()
        if (!peerSupportsL2cap || peerPayload.l2capPsm == 0u.toUShort()) return
        s.launch {
            val channel = l2capManager.openChannel(peerId, peerPayload.l2capPsm.toInt())
            if (channel != null) {
                diagnosticSink.emit(
                    DiagnosticCode.TRANSPORT_MODE_CHANGED,
                    Severity.INFO,
                ) { "L2CAP channel opened to peer=${peerId.toHex()}, psm=${channel.psm}" }
            }
        }
    }

    internal companion object {
        const val POWER_MODE_UNKNOWN = -1

        fun shouldInitiate(
            localPowerMode: Int,
            remotePowerMode: Int,
            localKeyHash: ByteArray,
            remoteKeyHash: ByteArray?,
            localPeerId: ByteArray,
            remotePeerId: ByteArray,
        ): Boolean {
            if (remotePowerMode != POWER_MODE_UNKNOWN && localPowerMode != remotePowerMode) {
                return localPowerMode < remotePowerMode
            }
            if (remoteKeyHash != null && localKeyHash.size >= 12 && remoteKeyHash.size >= 12) {
                return compareUnsignedBytes(localKeyHash, remoteKeyHash) > 0
            }
            return compareUnsignedBytes(localPeerId, remotePeerId) > 0
        }

        internal fun compareUnsignedBytes(a: ByteArray, b: ByteArray): Int {
            val len = minOf(a.size, b.size)
            for (i in 0 until len) {
                val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
                if (diff != 0) return diff
            }
            return a.size - b.size
        }
    }
}

internal sealed class PeerAction {
    object Rejected : PeerAction()
    object Skipped : PeerAction()
    data class Accepted(
        val peerId: ByteArray,
        val isNewPeer: Boolean,
        val keyChangeEvent: KeyChangeEvent?,
        val handshakeMessage: ByteArray?,
        val handshakeRateLimited: Boolean,
        val advertisedPsm: Int = 0,
    ) : PeerAction()
}
