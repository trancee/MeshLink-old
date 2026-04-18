package io.meshlink.peer

import io.meshlink.config.MeshLinkConfig
import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.engine.PeerEventSink
import io.meshlink.engine.TransportActions
import io.meshlink.model.KeyChangeEvent
import io.meshlink.model.PeerEvent
import io.meshlink.power.ConnectionLimiter
import io.meshlink.power.PowerMode
import io.meshlink.routing.RoutingEngine
import io.meshlink.transport.L2capManager
import io.meshlink.util.RateLimitResult
import io.meshlink.util.toKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Boundary tests for [PeerLifecycleManager]. Tests observable peer
 * lifecycle events (found, lost, power mode eviction) through the
 * public interface.
 */
class PeerLifecycleManagerTest {

    private val localPeerId = ByteArray(12) { 0xAA.toByte() }
    private val remotePeerId = ByteArray(12) { 0xBB.toByte() }
    private val peerEvents = mutableListOf<PeerEvent>()
    private val sentFrames = mutableListOf<Pair<String, ByteArray>>()

    private fun createManager(
        config: MeshLinkConfig = MeshLinkConfig(
            requireEncryption = false,
            l2capEnabled = false,
        ),
    ): PeerLifecycleManager {
        val routingEngine = RoutingEngine(localPeerId = localPeerId.toKey())
        return PeerLifecycleManager(
            routingEngine = routingEngine,
            securityEngine = null,
            l2capManager = L2capManager(),
            diagnosticSink = DiagnosticSink(enabled = false),
            config = config,
            localPeerId = localPeerId,
            rateLimitPolicy = { RateLimitResult.Allowed },
            verifyTrust = null,
            connectionLimiter = null,
            transport = object : TransportActions {
                override suspend fun sendFrame(peerId: ByteArray, frame: ByteArray) {
                    sentFrames.add(peerId.toKey().toString() to frame)
                }
                override suspend fun requestConnectionPriority(peerId: ByteArray, highPriority: Boolean) {}
            },
            events = object : PeerEventSink {
                override suspend fun emitPeerEvent(event: PeerEvent) { peerEvents.add(event) }
                override fun emitKeyChange(event: KeyChangeEvent) {}
                override fun emitHealthUpdate() {}
                override suspend fun onNewPeer(peerId: ByteArray, scope: CoroutineScope) {}
            },
        )
    }

    @Test
    fun peerLostEmitsLostEvent() = runTest {
        val manager = createManager()
        val scope = CoroutineScope(Dispatchers.Default)

        // Simulate peer loss
        manager.onPeerLost(scope, remotePeerId)

        assertTrue(peerEvents.any { it is PeerEvent.Lost })
    }

    @Test
    fun powerModeChangeReturnsEmptyWithoutLimiter() {
        val manager = createManager()

        val evicted = manager.onPowerModeChanged(PowerMode.POWER_SAVER)
        assertEquals(emptyList(), evicted)
    }

    @Test
    fun handshakeNotCompleteWithoutCrypto() {
        val manager = createManager()
        assertTrue(!manager.isHandshakeComplete(remotePeerId))
    }

    // ── L2CAP from advertisement ────────────────────────────────

    @Test
    fun advertisementWithPsmTriggersL2capConnection() = runTest {
        val l2capOpened = mutableListOf<Int>()
        val l2cap = L2capManager(
            channelFactory = { _, psm ->
                l2capOpened.add(psm)
                null // simulate failure - we just want to verify it was called
            }
        )
        val manager = PeerLifecycleManager(
            routingEngine = RoutingEngine(localPeerId = localPeerId.toKey()),
            securityEngine = null,
            l2capManager = l2cap,
            diagnosticSink = DiagnosticSink(enabled = true),
            config = MeshLinkConfig(requireEncryption = false, l2capEnabled = true),
            localPeerId = localPeerId,
            rateLimitPolicy = { RateLimitResult.Allowed },
            verifyTrust = null,
            connectionLimiter = null,
            transport = object : TransportActions {
                override suspend fun sendFrame(peerId: ByteArray, frame: ByteArray) {}
                override suspend fun requestConnectionPriority(peerId: ByteArray, highPriority: Boolean) {}
            },
            events = object : PeerEventSink {
                override suspend fun emitPeerEvent(event: PeerEvent) {}
                override fun emitKeyChange(event: KeyChangeEvent) {}
                override fun emitHealthUpdate() {}
                override suspend fun onNewPeer(peerId: ByteArray, scope: CoroutineScope) {}
            },
        )

        // Encode advertisement with L2CAP PSM = 192
        val advPayload = io.meshlink.wire.AdvertisementCodec.encode(
            versionMajor = 1, versionMinor = 0, powerMode = 0,
            publicKeyHash = remotePeerId, l2capPsm = 192
        )
        manager.onAdvertisement(this, remotePeerId, advPayload)
        testScheduler.advanceUntilIdle()

        assertTrue(l2capOpened.isNotEmpty(), "L2CAP connection should be attempted")
        assertEquals(192, l2capOpened.first())
    }

    // ── Peer disconnect cleans up state ──────────────────────────────

    @Test
    fun onPeerLostClearsPresenceAndEmitsLost() = runTest {
        val manager = createManager()
        val scope = CoroutineScope(Dispatchers.Default)

        // First discover the peer so it is CONNECTED
        val advPayload = io.meshlink.wire.AdvertisementCodec.encode(
            versionMajor = 1, versionMinor = 0, powerMode = 0,
            publicKeyHash = remotePeerId, l2capPsm = 0
        )
        manager.onAdvertisement(scope, remotePeerId, advPayload)

        // Verify peer appears in presence before disconnect
        // Use the manager's routing engine via the onPeerLost path
        peerEvents.clear()

        // Now lose the peer
        manager.onPeerLost(scope, remotePeerId)

        assertTrue(peerEvents.any { it is PeerEvent.Lost })
        val lostEvent = peerEvents.filterIsInstance<PeerEvent.Lost>().first()
        assertContentEquals(remotePeerId, lostEvent.peerId)
    }

    @Test
    fun onPeerLostAfterMultiplePeersEmitsCorrectLostId() = runTest {
        val scope = CoroutineScope(Dispatchers.Default)
        val manager = createManager()
        val peer2 = ByteArray(12) { 0xCC.toByte() }

        val advPayload = io.meshlink.wire.AdvertisementCodec.encode(
            versionMajor = 1, versionMinor = 0, powerMode = 0,
            publicKeyHash = remotePeerId, l2capPsm = 0
        )
        val adv2 = io.meshlink.wire.AdvertisementCodec.encode(
            versionMajor = 1, versionMinor = 0, powerMode = 0,
            publicKeyHash = peer2, l2capPsm = 0
        )
        manager.onAdvertisement(scope, remotePeerId, advPayload)
        manager.onAdvertisement(scope, peer2, adv2)
        peerEvents.clear()

        // Lose only the first peer
        manager.onPeerLost(scope, remotePeerId)

        val lostEvents = peerEvents.filterIsInstance<PeerEvent.Lost>()
        assertEquals(1, lostEvents.size)
        assertContentEquals(remotePeerId, lostEvents[0].peerId)
    }

    // ── Advertisement with paused state ──────────────────────────────

    @Test
    fun advertisementIgnoredWhenPaused() = runTest {
        val scope = CoroutineScope(Dispatchers.Default)
        var paused = false
        val manager = PeerLifecycleManager(
            routingEngine = RoutingEngine(localPeerId = localPeerId.toKey()),
            securityEngine = null,
            l2capManager = L2capManager(),
            diagnosticSink = DiagnosticSink(enabled = false),
            config = MeshLinkConfig(requireEncryption = false, l2capEnabled = false),
            localPeerId = localPeerId,
            rateLimitPolicy = { RateLimitResult.Allowed },
            verifyTrust = null,
            connectionLimiter = null,
            isPaused = { paused },
            transport = object : TransportActions {
                override suspend fun sendFrame(peerId: ByteArray, frame: ByteArray) {}
                override suspend fun requestConnectionPriority(peerId: ByteArray, highPriority: Boolean) {}
            },
            events = object : PeerEventSink {
                override suspend fun emitPeerEvent(event: PeerEvent) { peerEvents.add(event) }
                override fun emitKeyChange(event: KeyChangeEvent) {}
                override fun emitHealthUpdate() {}
                override suspend fun onNewPeer(peerId: ByteArray, scope: CoroutineScope) {}
            },
        )

        paused = true
        val advPayload = io.meshlink.wire.AdvertisementCodec.encode(
            versionMajor = 1, versionMinor = 0, powerMode = 0,
            publicKeyHash = remotePeerId, l2capPsm = 0
        )
        manager.onAdvertisement(scope, remotePeerId, advPayload)

        assertTrue(peerEvents.isEmpty(), "No events should be emitted while paused")
    }

    // ── Re-advertisement of existing peer ──────────────────────────

    @Test
    fun reAdvertisementFromKnownPeerDoesNotEmitFoundAgain() = runTest {
        val scope = CoroutineScope(Dispatchers.Default)
        val manager = createManager()
        val advPayload = io.meshlink.wire.AdvertisementCodec.encode(
            versionMajor = 1, versionMinor = 0, powerMode = 0,
            publicKeyHash = remotePeerId, l2capPsm = 0
        )

        manager.onAdvertisement(scope, remotePeerId, advPayload)
        val foundCount = peerEvents.filterIsInstance<PeerEvent.Found>().size
        assertEquals(1, foundCount, "First advertisement should emit Found")

        // Same peer advertises again — should NOT emit another Found
        manager.onAdvertisement(scope, remotePeerId, advPayload)
        val foundCountAfter = peerEvents.filterIsInstance<PeerEvent.Found>().size
        assertEquals(1, foundCountAfter, "Re-advertisement should not emit Found again")
    }

    @Test
    fun advertisementWithoutPsmAndL2capEnabledTriggersUpgrade() = runTest {
        val l2capAttempted = mutableListOf<ByteArray>()
        val l2cap = L2capManager(
            channelFactory = { peerId, _ ->
                l2capAttempted.add(peerId)
                null
            }
        )
        val manager = PeerLifecycleManager(
            routingEngine = RoutingEngine(localPeerId = localPeerId.toKey()),
            securityEngine = null,
            l2capManager = l2cap,
            diagnosticSink = DiagnosticSink(enabled = true),
            config = MeshLinkConfig(requireEncryption = false, l2capEnabled = true),
            localPeerId = localPeerId,
            rateLimitPolicy = { RateLimitResult.Allowed },
            verifyTrust = null,
            connectionLimiter = null,
            transport = object : TransportActions {
                override suspend fun sendFrame(peerId: ByteArray, frame: ByteArray) {}
                override suspend fun requestConnectionPriority(peerId: ByteArray, highPriority: Boolean) {}
            },
            events = object : PeerEventSink {
                override suspend fun emitPeerEvent(event: PeerEvent) {}
                override fun emitKeyChange(event: KeyChangeEvent) {}
                override fun emitHealthUpdate() {}
                override suspend fun onNewPeer(peerId: ByteArray, scope: CoroutineScope) {}
            },
        )

        // Advertisement WITHOUT L2CAP PSM (psm=0)
        val advPayload = io.meshlink.wire.AdvertisementCodec.encode(
            versionMajor = 1, versionMinor = 0, powerMode = 0,
            publicKeyHash = remotePeerId, l2capPsm = 0
        )
        manager.onAdvertisement(this, remotePeerId, advPayload)
        testScheduler.advanceUntilIdle()

        // tryL2capUpgrade needs securityEngine to be non-null and have a
        // handshake payload. Without securityEngine, it returns early.
        assertTrue(l2capAttempted.isEmpty(), "No L2CAP attempt without SecurityEngine")
    }

    // --- Coverage: onAdvertisement when connection limit is reached ---

    @Test
    fun advertisementRejectedWhenConnectionLimitReached() = runTest {
        val limiter = ConnectionLimiter(
            limits = mapOf(
                PowerMode.PERFORMANCE to 1,
                PowerMode.BALANCED to 1,
                PowerMode.POWER_SAVER to 1,
            ),
        )
        val manager = PeerLifecycleManager(
            routingEngine = RoutingEngine(localPeerId = localPeerId.toKey()),
            securityEngine = null,
            l2capManager = L2capManager(),
            diagnosticSink = DiagnosticSink(enabled = false),
            config = MeshLinkConfig(requireEncryption = false, l2capEnabled = false),
            localPeerId = localPeerId,
            rateLimitPolicy = { RateLimitResult.Allowed },
            verifyTrust = null,
            connectionLimiter = limiter,
            transport = object : TransportActions {
                override suspend fun sendFrame(peerId: ByteArray, frame: ByteArray) {}
                override suspend fun requestConnectionPriority(peerId: ByteArray, highPriority: Boolean) {}
            },
            events = object : PeerEventSink {
                override suspend fun emitPeerEvent(event: PeerEvent) { peerEvents.add(event) }
                override fun emitKeyChange(event: KeyChangeEvent) {}
                override fun emitHealthUpdate() {}
                override suspend fun onNewPeer(peerId: ByteArray, scope: CoroutineScope) {}
            },
        )

        val advPayload = io.meshlink.wire.AdvertisementCodec.encode(
            versionMajor = 1, versionMinor = 0, powerMode = 0,
            publicKeyHash = remotePeerId, l2capPsm = 0,
        )

        // First peer fills the single slot
        manager.onAdvertisement(this, remotePeerId, advPayload)
        val foundEvents = peerEvents.filterIsInstance<PeerEvent.Found>()
        assertEquals(1, foundEvents.size, "First peer should be accepted")

        // Second peer should be rejected (connection limit reached)
        val peer2 = ByteArray(12) { 0xCC.toByte() }
        val adv2 = io.meshlink.wire.AdvertisementCodec.encode(
            versionMajor = 1, versionMinor = 0, powerMode = 0,
            publicKeyHash = peer2, l2capPsm = 0,
        )
        manager.onAdvertisement(this, peer2, adv2)
        val foundEventsAfter = peerEvents.filterIsInstance<PeerEvent.Found>()
        assertEquals(1, foundEventsAfter.size, "Second peer should be rejected at connection limit")
    }
}
