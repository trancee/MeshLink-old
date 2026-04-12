package io.meshlink.diagnostics

import io.meshlink.config.MeshLinkConfig
import io.meshlink.delivery.DeliveryPipeline
import io.meshlink.dispatch.OutboundTracker
import io.meshlink.model.TransferFailure
import io.meshlink.power.PowerManager
import io.meshlink.power.PowerMode
import io.meshlink.routing.RoutingEngine
import io.meshlink.transfer.TransferEngine
import io.meshlink.util.PauseManager
import io.meshlink.util.toKey
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Boundary tests for [MeshStateManager]. Verifies health snapshots,
 * sweep operations, and memory pressure shedding through the public
 * interface using real engine instances.
 */
class MeshStateManagerTest {

    private val localPeerId = ByteArray(12) { 0xAA.toByte() }

    private fun createManager(
        config: MeshLinkConfig = MeshLinkConfig(requireEncryption = false),
    ): Pair<MeshStateManager, MeshEngines> {
        val diagnosticSink = DiagnosticSink(enabled = false)
        val routingEngine = RoutingEngine(localPeerId = localPeerId.toKey())
        val engines = MeshEngines(
            routingEngine = routingEngine,
            transferEngine = TransferEngine(),
            outboundTracker = OutboundTracker(),
            deliveryPipeline = DeliveryPipeline(diagnosticSink = diagnosticSink),
            powerManager = PowerManager(),
            pauseManager = PauseManager(),
            securityEngine = null,
        )
        val manager = MeshStateManager(
            engines = engines,
            config = config,
            diagnosticSink = diagnosticSink,
            clock = { 0L },
            transferFailures = MutableSharedFlow(),
        )
        return Pair(manager, engines)
    }

    // ── Health snapshots ────────────────────────────────────────

    @Test
    fun snapshotReflectsDefaultState() {
        val (manager) = createManager()
        val health = manager.snapshot()

        assertEquals(0, health.connectedPeers)
        assertEquals(0, health.reachablePeers)
        assertEquals(0, health.activeTransfers)
        assertEquals(0, health.bufferUtilizationPercent)
        assertEquals(PowerMode.PERFORMANCE, health.powerMode)
    }

    @Test
    fun snapshotReflectsConnectedPeers() {
        val (manager, engines) = createManager()
        val peer = ByteArray(12) { 0xBB.toByte() }.toKey()
        engines.routingEngine.presence.peerSeen(peer)

        val health = manager.snapshot()
        assertEquals(1, health.connectedPeers)
        assertEquals(1, health.reachablePeers)
    }

    // ── Sweep operations ────────────────────────────────────────

    @Test
    fun sweepReturnsEvictedPeerHexIds() {
        val (manager, engines) = createManager()
        val peer = ByteArray(12) { 0xBB.toByte() }
        engines.routingEngine.presence.peerSeen(peer.toKey())

        // First sweep: miss → DISCONNECTED (2-sweep hardening)
        val first = manager.sweep(emptySet())
        assertTrue(first.isEmpty())

        // Second sweep: miss → GONE (evicted)
        val second = manager.sweep(emptySet())
        assertEquals(1, second.size)
    }

    @Test
    fun sweepStaleTransfersReturnsCount() {
        val (manager, engines) = createManager()

        // No stale transfers → 0
        assertEquals(0, manager.sweepStaleTransfers(1000L))
    }

    @Test
    fun sweepStaleReassembliesReturnsCount() {
        val (manager) = createManager()
        assertEquals(0, manager.sweepStaleReassemblies(1000L))
    }

    // ── Memory pressure shedding ────────────────────────────────

    @Test
    fun shedMemoryPressureReturnsEmptyWhenBufferLow() {
        val (manager) = createManager()

        // Buffer utilization is 0% → no shedding
        val actions = manager.shedMemoryPressure()
        assertTrue(actions.isEmpty())
    }

    // ── Clear all ───────────────────────────────────────────────

    @Test
    fun clearAllResetsEngineState() {
        val (manager, engines) = createManager()
        val peer = ByteArray(12) { 0xBB.toByte() }.toKey()
        engines.routingEngine.presence.peerSeen(peer)
        assertEquals(1, manager.snapshot().connectedPeers)

        manager.clearAll()
        assertEquals(0, manager.snapshot().connectedPeers)
    }
}
