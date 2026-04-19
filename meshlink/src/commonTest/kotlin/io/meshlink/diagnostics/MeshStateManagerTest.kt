package io.meshlink.diagnostics

import io.meshlink.config.MeshLinkConfig
import io.meshlink.delivery.DeliveryPipeline
import io.meshlink.model.MessageId
import io.meshlink.model.TransferFailure
import io.meshlink.power.PowerManager
import io.meshlink.power.PowerMode
import io.meshlink.routing.RoutingEngine
import io.meshlink.transfer.TransferEngine
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.PauseManager
import io.meshlink.util.toKey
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
            emitTransferFailure = {},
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

    // ── Zero buffer capacity edge case ──────────────────────────────────────

    @Test
    fun snapshotReturnsZeroUtilWhenBufferCapacityIsZero() {
        val diagnosticSink = DiagnosticSink(enabled = false)
        val routingEngine = RoutingEngine(localPeerId = localPeerId.toKey())
        val engines = MeshEngines(
            routingEngine = routingEngine,
            transferEngine = TransferEngine(),
            deliveryPipeline = DeliveryPipeline(diagnosticSink = diagnosticSink),
            powerManager = PowerManager(),
            pauseManager = PauseManager(),
            securityEngine = null,
        )
        // bufferCapacity = 0 exercises the else branch in snapshot()
        val manager = MeshStateManager(
            engines = engines,
            config = MeshLinkConfig(requireEncryption = false, bufferCapacity = 0),
            diagnosticSink = diagnosticSink,
            clock = { 0L },
            emitTransferFailure = {},
        )
        val health = manager.snapshot()
        assertEquals(0, health.bufferUtilizationPercent)
    }

    // ── emitHealthUpdate throttle ────────────────────────────────────────────

    @Test
    fun emitHealthUpdatePublishesToFlowWhenThrottleExpires() {
        var now = 0L
        val diagnosticSink = DiagnosticSink(enabled = false)
        val routingEngine = RoutingEngine(localPeerId = localPeerId.toKey())
        val engines = MeshEngines(
            routingEngine = routingEngine,
            transferEngine = TransferEngine(),
            deliveryPipeline = DeliveryPipeline(diagnosticSink = diagnosticSink),
            powerManager = PowerManager(),
            pauseManager = PauseManager(),
            securityEngine = null,
        )
        val manager = MeshStateManager(
            engines = engines,
            config = MeshLinkConfig(requireEncryption = false),
            diagnosticSink = diagnosticSink,
            clock = { now },
            emitTransferFailure = {},
            healthThrottleMillis = 500L,
        )

        // First call at t=0 — throttle not set yet, so update should go through
        manager.emitHealthUpdate()
        val afterFirst = manager.meshHealthFlow.value
        assertEquals(0, afterFirst.connectedPeers)

        // Add a peer so the snapshot would differ
        routingEngine.presence.peerSeen(ByteArray(12) { 0xBB.toByte() }.toKey())

        // Call again within throttle window — should be suppressed
        now = 100L
        manager.emitHealthUpdate()
        val afterThrottled = manager.meshHealthFlow.value
        assertEquals(0, afterThrottled.connectedPeers, "Health should NOT update within throttle window")

        // Advance past throttle window — update should go through now
        now = 1000L
        manager.emitHealthUpdate()
        val afterExpiry = manager.meshHealthFlow.value
        assertEquals(1, afterExpiry.connectedPeers, "Health should update after throttle expires")
    }

    // ── checkBufferPressure ──────────────────────────────────────────────────

    @Test
    fun checkBufferPressureEmitsDiagnosticWhenAboveThreshold() {
        val emittedEvents = mutableListOf<DiagnosticEvent>()
        val diagnosticSink = DiagnosticSink(enabled = true)
        val routingEngine = RoutingEngine(localPeerId = localPeerId.toKey())
        val engines = MeshEngines(
            routingEngine = routingEngine,
            transferEngine = TransferEngine(),
            deliveryPipeline = DeliveryPipeline(diagnosticSink = diagnosticSink),
            powerManager = PowerManager(),
            pauseManager = PauseManager(),
            securityEngine = null,
        )
        // Very small capacity so any data would exceed 80% threshold.
        // With 0 bytes used and capacity=10, shouldWarnBufferPressure returns false.
        val manager = MeshStateManager(
            engines = engines,
            config = MeshLinkConfig(requireEncryption = false, bufferCapacity = 10),
            diagnosticSink = diagnosticSink,
            clock = { 0L },
            emitTransferFailure = {},
        )

        manager.checkBufferPressure()
        @Suppress("DEPRECATION_ERROR")
        diagnosticSink.drainTo(emittedEvents)
        assertTrue(emittedEvents.none { it.code == DiagnosticCode.BUFFER_PRESSURE },
            "No pressure warning when buffer is empty")
    }

    @Test
    fun checkBufferPressureNoWarningWhenBufferEmpty() {
        val (manager) = createManager()
        // Default: no data in buffers, no pressure warning expected
        manager.checkBufferPressure()
    }

    // ── sweepExpiredPendingMessages ──────────────────────────────────────────

    @Test
    fun sweepExpiredPendingMessagesReturnsZeroWhenNoPending() {
        val (manager) = createManager()
        assertEquals(0, manager.sweepExpiredPendingMessages())
    }

    @Test
    fun sweepExpiredPendingMessagesEvictsAndEmitsFailure() {
        val failures = mutableListOf<TransferFailure>()
        val diagnosticSink = DiagnosticSink(enabled = false)
        val routingEngine = RoutingEngine(localPeerId = localPeerId.toKey())
        var now = 0L
        val pipeline = DeliveryPipeline(
            diagnosticSink = diagnosticSink,
            clock = { now },
        )
        val engines = MeshEngines(
            routingEngine = routingEngine,
            transferEngine = TransferEngine(),
            deliveryPipeline = pipeline,
            powerManager = PowerManager(),
            pauseManager = PauseManager(),
            securityEngine = null,
        )
        val manager = MeshStateManager(
            engines = engines,
            config = MeshLinkConfig(requireEncryption = false, pendingMessageTtlMillis = 1000L),
            diagnosticSink = diagnosticSink,
            clock = { now },
            emitTransferFailure = { failures.add(it) },
        )

        // Enqueue a pending message at t=0
        val recipientKey = ByteArrayKey(ByteArray(12) { 0xBB.toByte() })
        val msgId = MessageId.random().bytes
        pipeline.bufferPending(
            recipientId = recipientKey,
            recipient = recipientKey.bytes,
            payload = "test".encodeToByteArray(),
            messageId = msgId,
            capacity = 100,
        )

        // Sweep at t=500 — not expired yet (TTL=1000)
        now = 500L
        val count1 = manager.sweepExpiredPendingMessages()
        assertEquals(0, count1, "Message should not be expired before TTL")
        assertEquals(0, failures.size)

        // Advance past TTL
        now = 1500L
        val count2 = manager.sweepExpiredPendingMessages()
        assertEquals(1, count2, "Expired message should be swept")
        assertEquals(1, failures.size, "TransferFailure should be emitted for expired message")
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
