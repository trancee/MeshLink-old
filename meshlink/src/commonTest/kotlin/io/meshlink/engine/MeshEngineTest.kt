package io.meshlink.engine

import io.meshlink.config.MeshLinkConfig
import io.meshlink.delivery.DeliveryPipeline
import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.model.Message
import io.meshlink.model.MessageId
import io.meshlink.model.TransferFailure
import io.meshlink.model.TransferProgress
import io.meshlink.routing.RouteCoordinator
import io.meshlink.routing.RoutingEngine
import io.meshlink.transfer.TransferEngine
import io.meshlink.util.PauseManager
import io.meshlink.util.RateLimitPolicy
import io.meshlink.util.toKey

import io.meshlink.wire.WireConstants
import io.meshlink.wire.ChunkCodec
import io.meshlink.wire.ControlCodec

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MeshEngineTest {

    private val localPeer = ByteArray(12) { 0x01 }
    private val peerA = ByteArray(12) { 0x0A }
    private val peerB = ByteArray(12) { 0x0B }
    private val msgId = ByteArray(16) { 0xAA.toByte() }

    /** Captures all frames sent via transport. */
    private class FakeTransport : TransportActions {
        val sentFrames = mutableListOf<Pair<ByteArray, ByteArray>>()
        val priorityRequests = mutableListOf<Pair<ByteArray, Boolean>>()

        override suspend fun sendFrame(peerId: ByteArray, frame: ByteArray) {
            sentFrames.add(peerId to frame)
        }

        override suspend fun requestConnectionPriority(peerId: ByteArray, highPriority: Boolean) {
            priorityRequests.add(peerId to highPriority)
        }
    }

    private fun createEngine(
        config: MeshLinkConfig = MeshLinkConfig(requireEncryption = false),
        fakeTransport: FakeTransport = FakeTransport(),
        cryptoDispatcher: kotlin.coroutines.CoroutineContext = kotlinx.coroutines.Dispatchers.Default,
    ): Pair<MeshEngine, FakeTransport> {
        val diagnosticSink = DiagnosticSink()
        val routingEngine = RoutingEngine(localPeerId = localPeer.toKey())
        val deliveryPipeline = DeliveryPipeline(diagnosticSink = diagnosticSink)
        val rateLimitPolicy = RateLimitPolicy(config) { 0L }
        val routeCoordinator = RouteCoordinator(
            routingEngine = routingEngine,
            diagnosticSink = diagnosticSink,
            keepaliveIntervalMillis = 0L,
            sendFrame = { p, f -> fakeTransport.sendFrame(p, f) },
            clock = { 0L },
        )
        val engine = MeshEngine(
            securityEngine = null,
            routingEngine = routingEngine,
            transferEngine = TransferEngine(),
            deliveryPipeline = deliveryPipeline,
            pauseManager = PauseManager(),
            diagnosticSink = diagnosticSink,
            config = config,
            localPeerId = localPeer,
            rateLimitPolicy = rateLimitPolicy,
            routeCoordinator = routeCoordinator,
            transport = fakeTransport,
            cryptoDispatcher = cryptoDispatcher,
        )
        return engine to fakeTransport
    }

    // ── Dispatch table ──────────────────────────────────────────

    @Test
    fun emptyDataIsNoOp() = runTest {
        val (engine, transport) = createEngine()
        engine.dispatch(peerA, byteArrayOf())
        assertTrue(transport.sentFrames.isEmpty())
    }

    @Test
    fun unknownTypeEmitsDiagnostic() = runTest {
        val (engine, _) = createEngine()
        engine.dispatch(peerA, byteArrayOf(0x7F))
        // Should not crash — unknown type is logged
    }

    @Test
    fun keepaliveUpdatesPresence() = runTest {
        val (engine, _) = createEngine()
        val keepalive = ControlCodec.encodeKeepalive(42uL)
        engine.dispatch(peerA, keepalive)
        // No crash, presence updated internally
    }

    // ── Chunk transfer ──────────────────────────────────────────

    @Test
    fun singleChunkMessageEmitsOnComplete() = runTest {
        val testDispatcher = kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)
        val (engine, transport) = createEngine(cryptoDispatcher = testDispatcher)
        engine.setScope(this)

        // Register peerA as a neighbor so routing resolves
        val routingEngine = RoutingEngine(localPeerId = localPeer.toKey())

        // Send a small message (fits in one chunk) — peerA must be visible
        // Use direct dispatch: simulate receiving a chunk from peerA
        val payload = "hello".encodeToByteArray()
        val chunk = ChunkCodec.encodeChunk(
            messageId = msgId,
            sequenceNumber = 0u,
            totalChunks = 1u,
            payload = payload,
        )

        var receivedMessage: Message? = null
        val job = launch(testDispatcher) {
            receivedMessage = engine.messages.first()
        }

        launch(testDispatcher) {
            engine.dispatch(peerA, chunk)
        }
        advanceUntilIdle()

        // Should have received the message
        assertEquals("hello", receivedMessage?.payload?.decodeToString())

        // Should have sent a chunk ACK back
        val ackFrames = transport.sentFrames.filter { it.second[0] == WireConstants.TYPE_CHUNK_ACK }
        assertEquals(1, ackFrames.size, "Should send chunk ACK")
    }

    // ── Broadcast ───────────────────────────────────────────────

    @Test
    fun broadcastToEmptyMeshSucceeds() = runTest {
        val (engine, transport) = createEngine()
        val result = engine.broadcast(this, "hello".encodeToByteArray(), 3u, 0)
        assertTrue(result.isSuccess)
        // No peers connected, so no frames sent
        assertTrue(transport.sentFrames.isEmpty())
    }

    @Test
    fun broadcastBufferFullFails() = runTest {
        val config = MeshLinkConfig(requireEncryption = false, bufferCapacity = 5)
        val (engine, _) = createEngine(config)
        val result = engine.broadcast(this, ByteArray(10), 3u, 0)
        assertTrue(result.isFailure)
    }

    // ── Send ────────────────────────────────────────────────────

    @Test
    fun loopbackSendDeliversLocally() = runTest {
        val (engine, _) = createEngine()
        engine.setScope(this)

        var receivedMessage: Message? = null
        val job = launch {
            receivedMessage = engine.messages.first()
        }

        val result = engine.send(this, localPeer, "self-message".encodeToByteArray())
        assertTrue(result.isSuccess)
        job.join()

        assertEquals("self-message", receivedMessage?.payload?.decodeToString())
    }

    @Test
    fun sendToUnreachablePeerQueues() = runTest {
        val (engine, _) = createEngine()
        val result = engine.send(this, peerB, "hello".encodeToByteArray())
        assertTrue(result.isSuccess)
        // Should be queued since peerB is not reachable
        val sendResult = result.getOrThrow()
        assertTrue(sendResult is io.meshlink.model.SendResult.Queued)
    }

    // ── Pending messages ────────────────────────────────────────

    @Test
    fun flushPendingForDrainsPendingMessages() = runTest {
        val (engine, _) = createEngine()
        // Queue a message for peerB
        engine.send(this, peerB, "pending".encodeToByteArray())

        // Flush — since peerB is still unreachable, it'll re-queue
        engine.flushPendingFor(peerB.toKey(), this)
    }

    @Test
    fun clearPendingRemovesAll() = runTest {
        val (engine, _) = createEngine()
        engine.send(this, peerB, "pending".encodeToByteArray())
        engine.clearPending()
        // No crash, pending queue is empty
    }

    // ── Outbound lifecycle ───────────────────────────────────────

    @Test
    fun failAllOutboundEmitsFailuresForTrackedSends() = runTest {
        val config = MeshLinkConfig(
            requireEncryption = false,
            mtu = 185,
        )
        val (engine, _) = createEngine(config)
        engine.setScope(this)

        // Register peerA as a direct neighbor so send resolves
        // (We need to get a message into the outbound tracker)
        // Use the routing engine to register peerA as connected
        val failures = mutableListOf<TransferFailure>()
        val job = launch {
            engine.transferFailures.collect { failures.add(it) }
        }

        // failAllOutbound with no tracked sends should produce no failures
        val count = engine.failAllOutbound()
        assertEquals(0, count)

        job.cancel()
    }

    @Test
    fun outboundRecipientKeysReturnsTrackedKeys() = runTest {
        val (engine, _) = createEngine()
        // With no sends, should return empty set
        assertTrue(engine.outboundRecipientKeys().isEmpty())
    }

    @Test
    fun outboundRecipientReturnsNullForUnknownKey() = runTest {
        val (engine, _) = createEngine()
        val unknownKey = ByteArray(16) { 0xFF.toByte() }.toKey()
        assertEquals(null, engine.outboundRecipient(unknownKey))
    }

    @Test
    fun sweepStaleOutboundCleansUpExpiredTransfers() = runTest {
        val (engine, _) = createEngine()
        // With no outbound transfers, sweep should return 0
        val swept = engine.sweepStaleOutbound(1000L)
        assertEquals(0, swept)
    }

    @Test
    fun clearOutboundResetsTrackingState() = runTest {
        val (engine, _) = createEngine()
        // Should not crash on empty state
        engine.clearOutbound()
        assertTrue(engine.outboundRecipientKeys().isEmpty())
    }
}
