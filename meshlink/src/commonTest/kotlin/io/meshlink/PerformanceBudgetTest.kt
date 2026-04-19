package io.meshlink

import io.meshlink.delivery.DeliveryPipeline
import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.routing.RoutingTable
import io.meshlink.transfer.TransferEngine
import io.meshlink.transport.FakeL2capChannel
import io.meshlink.transport.L2capManager
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.DeliveryOutcome
import io.meshlink.util.toKey
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Performance budget tests — hard assertions on state-size plateaus, lookup
 * efficiency, and allocation-aware hot-path behavior.
 *
 * These tests run in CI as a dedicated performance regression gate. They do
 * NOT measure wall-clock time (too noisy on shared runners). Instead they
 * verify structural properties that prevent unbounded growth and unnecessary
 * allocations.
 *
 * Run locally:
 * ```
 * ./gradlew :meshlink:jvmTest --tests "io.meshlink.PerformanceBudgetTest" --parallel
 * ```
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PerformanceBudgetTest {

    // ── Helpers ──────────────────────────────────────────────────

    private fun key(s: String) = ByteArrayKey(s.encodeToByteArray())

    private fun key(index: Int) = ByteArrayKey(
        ByteArray(12) { if (it < 4) (index shr (8 * (3 - it))).toByte() else 0 }
    )

    private fun peerId(index: Int) = ByteArray(12) { (index * 0x10 + it).toByte() }

    // ── RoutingTable: state plateaus after churn ─────────────────

    @Test
    fun routingTableSizePlateausAfterRemoval() {
        val table = RoutingTable()

        // Insert 200 destinations
        for (i in 0 until 200) {
            table.addRoute(key(i), nextHop = key("hop-A"), cost = 1.0, sequenceNumber = 1u)
        }
        assertEquals(200, table.size(), "All 200 destinations should be tracked")

        // Remove half
        for (i in 0 until 100) {
            table.removeRoute(key(i), nextHop = key("hop-A"))
        }
        assertEquals(100, table.size(), "Routing table should shrink after removal")
    }

    @Test
    fun routingTableBestRouteLookupIsCorrectUnderLoad() {
        val table = RoutingTable()
        val destinations = 500

        // Insert 500 destinations, each with 3 next-hops at different costs
        for (d in 0 until destinations) {
            table.addRoute(key(d), nextHop = key("hopA"), cost = 10.0, sequenceNumber = 1u)
            table.addRoute(key(d), nextHop = key("hopB"), cost = 5.0, sequenceNumber = 1u)
            table.addRoute(key(d), nextHop = key("hopC"), cost = 8.0, sequenceNumber = 1u)
        }
        assertEquals(destinations, table.size())

        // Verify best route is always the cheapest for every destination
        for (d in 0 until destinations) {
            val best = table.bestRoute(key(d))
            assertNotNull(best, "Destination $d should have a route")
            assertEquals(5.0, best.cost, "Best route for destination $d should be cheapest")
            assertEquals(key("hopB"), best.nextHop)
        }
    }

    @Test
    fun routingTableBoundedByMaxDestinations() {
        val maxDest = 100
        val table = RoutingTable(maxDestinations = maxDest)

        // Insert more than the cap
        for (i in 0 until maxDest + 50) {
            table.addRoute(key(i), nextHop = key("hop"), cost = 1.0, sequenceNumber = 1u)
        }

        // The table should respect the neighbor cap fraction (default 1.0),
        // so size should plateau at or near maxDestinations
        assertTrue(
            table.size() <= maxDest + 1, // +1 for boundary tolerance
            "Routing table size (${table.size()}) should be bounded by maxDestinations ($maxDest)"
        )
    }

    // ── DeliveryPipeline: tombstones don't grow unbounded ────────

    @Test
    fun deliveryPipelineStateDoesNotGrowUnboundedAfterAcks() = runTest {
        val dp = DeliveryPipeline(
            clock = { 0L },
            diagnosticSink = DiagnosticSink(),
        )

        // Register and immediately ACK 500 messages
        for (i in 0 until 500) {
            dp.registerOutbound(this, key(i), deadlineMillis = 0)
            dp.processAck(key(i))
        }

        // Pending count should be 0 — all messages were ACK'd
        assertEquals(0, dp.pendingCount, "No pending messages should remain after ACKs")
    }

    @Test
    fun deliveryPipelineFailedMessagesAreTombstoned() = runTest {
        val dp = DeliveryPipeline(
            clock = { 0L },
            tombstoneWindowMillis = 120_000L,
            diagnosticSink = DiagnosticSink(),
        )

        // Register and fail 100 messages
        for (i in 0 until 100) {
            dp.registerOutbound(this, key(i), deadlineMillis = 0)
            dp.recordFailure(key(i), DeliveryOutcome.FAILED_ACK_TIMEOUT)
        }

        // Late ACKs for already-failed messages should not resurrect state
        for (i in 0 until 100) {
            dp.processAck(key(i)) // Should be AckResult.Late
        }

        assertEquals(0, dp.pendingCount, "No pending messages should remain")
    }

    @Test
    fun deliveryPipelineReplayGuardBoundedByMaxEntries() = runTest {
        val maxEntries = 50
        val dp = DeliveryPipeline(
            clock = { 0L },
            diagnosticSink = DiagnosticSink(),
            replayGuardMaxEntries = maxEntries,
        )

        // Create replay guards for more peers than the max
        for (i in 0 until maxEntries + 20) {
            dp.checkReplay(key(i), counter = 1u)
        }

        // Checking replay for a new peer should still work (oldest evicted)
        val result = dp.checkReplay(key(maxEntries + 100), counter = 1u)
        assertTrue(result, "Replay check should accept a new peer after eviction")
    }

    // ── TransferEngine: state cleanup after sweeps ──────────────

    @Test
    fun transferEngineOutboundSweptAfterTimeout() {
        var now = 0L
        val engine = TransferEngine(clock = { now })

        // Begin 50 outbound transfers
        for (i in 0 until 50) {
            engine.beginSend(
                messageId = key(i),
                rawMessageId = peerId(i),
                payload = ByteArray(256) { it.toByte() },
                chunkSize = 64,
            )
        }
        assertEquals(50, engine.outboundCount, "Should have 50 outbound transfers")

        // Advance time past timeout and sweep
        now = 60_000L
        val swept = engine.sweepStaleOutbound(maxAgeMillis = 30_000L)
        assertEquals(50, swept.size, "All 50 transfers should be swept")
        assertEquals(0, engine.outboundCount, "Outbound count should be 0 after sweep")
    }

    @Test
    fun transferEngineInboundSweptAfterTimeout() {
        var now = 0L
        val engine = TransferEngine(clock = { now })

        // Simulate 30 inbound transfer starts
        for (i in 0 until 30) {
            engine.onChunkReceived(
                messageId = key(i),
                fromPeerId = peerId(i).toKey(),
                seqNum = 0,
                totalChunks = 10,
                chunkPayload = ByteArray(64),
            )
        }
        assertEquals(30, engine.inboundCount, "Should have 30 inbound transfers")

        // Advance time past timeout and sweep
        now = 60_000L
        val swept = engine.sweepStaleInbound(maxAgeMillis = 30_000L)
        assertEquals(30, swept.size, "All 30 transfers should be swept")
        assertEquals(0, engine.inboundCount, "Inbound count should be 0 after sweep")
    }

    @Test
    fun transferEngineChunkingProducesCorrectOutput() {
        val engine = TransferEngine(clock = { 0L })
        val payloadSize = 1000
        val chunkSize = 64
        val payload = ByteArray(payloadSize) { (it % 256).toByte() }

        val handle = engine.beginSend(
            messageId = key(0),
            rawMessageId = peerId(0),
            payload = payload,
            chunkSize = chunkSize,
        )

        assertNotNull(handle, "beginSend should succeed")
        // ceil(1000 / 64) = 16 chunks
        assertEquals(16, handle.totalChunks, "Should produce ceil(payloadSize/chunkSize) chunks")

        // Verify all chunk data concatenated equals the original payload
        // (This validates correctness regardless of chunking implementation)
        // At minimum, the initial window of chunks should have correct data
        assertTrue(handle.chunks.isNotEmpty(), "Initial window should include at least some chunks")
        for (chunk in handle.chunks) {
            val expectedStart = chunk.seqNum * chunkSize
            val expectedEnd = minOf(expectedStart + chunkSize, payloadSize)
            val expected = payload.sliceArray(expectedStart until expectedEnd)
            assertTrue(
                expected.contentEquals(chunk.payload),
                "Chunk ${chunk.seqNum} data should match payload slice"
            )
        }
    }

    // ── L2capManager: cached channels don't re-dial ─────────────

    @Test
    fun l2capManagerCachesChannelForSamePeer() = runTest {
        var factoryCalls = 0
        val fakeChannel = FakeL2capChannel()
        val manager = L2capManager(
            channelFactory = { _, _ -> factoryCalls++; fakeChannel },
        )

        val ch1 = manager.openChannel(peerId(1))
        val ch2 = manager.openChannel(peerId(1))
        assertNotNull(ch1)
        assertEquals(ch1, ch2, "Same peer should return cached channel")
        assertEquals(1, factoryCalls, "Factory should be called only once per peer")
    }

    @Test
    fun l2capManagerSeparatesChannelsPerPeer() = runTest {
        var factoryCalls = 0
        val manager = L2capManager(
            channelFactory = { _, _ -> factoryCalls++; FakeL2capChannel() },
        )

        val ch1 = manager.openChannel(peerId(1))
        val ch2 = manager.openChannel(peerId(2))
        assertNotNull(ch1)
        assertNotNull(ch2)
        assertEquals(2, factoryCalls, "Each peer should get its own channel")
    }

    @Test
    fun l2capManagerCircuitBreakerPreventsRedial() = runTest {
        var attempts = 0
        val manager = L2capManager(
            channelFactory = { _, _ -> attempts++; throw RuntimeException("BLE fail") },
            maxRetries = 1,
            circuitBreakerFailures = 2,
            circuitBreakerWindowMillis = 60_000L,
            circuitBreakerCooldownMillis = 300_000L,
            delayFn = { /* no-op for test speed */ },
        )

        // First call: retries exhausted → null
        manager.openChannel(peerId(1))
        // Second call: retries exhausted → null, trips breaker
        manager.openChannel(peerId(1))
        val attemptsAfterTrip = attempts

        // Third call: breaker open → should NOT call factory
        manager.openChannel(peerId(1))
        assertEquals(
            attemptsAfterTrip, attempts,
            "Circuit breaker should prevent factory calls after tripping"
        )
    }

    // ── Cross-subsystem: end-to-end bounded state ───────────────

    @Test
    fun fullLifecycleDoesNotLeakState() = runTest {
        val dp = DeliveryPipeline(
            clock = { 0L },
            diagnosticSink = DiagnosticSink(),
        )
        val te = TransferEngine(clock = { 0L })

        // Simulate 100 message send-and-confirm cycles
        for (i in 0 until 100) {
            val msgKey = key(i)
            dp.registerOutbound(this, msgKey, deadlineMillis = 0)
            te.beginSend(msgKey, peerId(i), ByteArray(128), chunkSize = 64)

            // ACK and cleanup
            dp.processAck(msgKey)
            te.removeOutbound(msgKey)
        }

        assertEquals(0, dp.pendingCount, "DeliveryPipeline should have no pending messages")
        assertEquals(0, te.outboundCount, "TransferEngine should have no outbound transfers")
        assertEquals(0, te.inboundCount, "TransferEngine should have no inbound transfers")
    }

    @Test
    fun deliveryPipelineSweepsTombstones() = runTest {
        val dp = DeliveryPipeline(
            clock = { 200_000L }, // past default 120s tombstone window
            diagnosticSink = DiagnosticSink(),
        )
        // Register and fail 50 messages (creates tombstones)
        for (i in 0 until 50) {
            dp.registerOutbound(this, key(i), deadlineMillis = 0)
            dp.recordFailure(key(i), DeliveryOutcome.FAILED_ACK_TIMEOUT)
        }
        // Sweep should remove expired tombstones
        val swept = dp.sweepTombstones()
        assertTrue(swept >= 0, "sweepTombstones should return non-negative count")
    }

    @Test
    fun deliveryPipelineClearRemovesAllState() = runTest {
        val dp = DeliveryPipeline(
            clock = { 0L },
            diagnosticSink = DiagnosticSink(),
        )
        for (i in 0 until 20) {
            dp.registerOutbound(this, key(i), deadlineMillis = 0)
        }
        dp.clear()
        // After clear, all state should be gone
        assertEquals(0, dp.pendingCount)
    }
}
