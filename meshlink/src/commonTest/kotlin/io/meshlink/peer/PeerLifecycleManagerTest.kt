package io.meshlink.peer

import io.meshlink.config.MeshLinkConfig
import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.engine.PeerEventSink
import io.meshlink.engine.TransportActions
import io.meshlink.model.KeyChangeEvent
import io.meshlink.model.PeerEvent
import io.meshlink.power.PowerMode
import io.meshlink.routing.RoutingEngine
import io.meshlink.transport.L2capManager
import io.meshlink.util.RateLimitResult
import io.meshlink.util.toKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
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
}
