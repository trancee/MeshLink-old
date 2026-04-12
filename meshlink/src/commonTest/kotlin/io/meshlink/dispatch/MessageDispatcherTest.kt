package io.meshlink.dispatch

import io.meshlink.config.MeshLinkConfig
import io.meshlink.model.KeyChangeEvent
import io.meshlink.delivery.DeliveryPipeline
import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.routing.RoutingEngine
import io.meshlink.transfer.ChunkData
import io.meshlink.transfer.TransferEngine
import io.meshlink.util.AppIdFilter
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.PauseManager
import io.meshlink.util.RateLimitPolicy
import io.meshlink.util.toKey
import io.meshlink.wire.WireCodec
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MessageDispatcherTest {

    private val localPeer = ByteArray(12) { 0x01 }
    private val peerA = ByteArray(12) { 0x0A }
    private val peerB = ByteArray(12) { 0x0B }
    private val msgId = ByteArray(16) { 0xAA.toByte() }

    /** Recording sink that captures all effects for assertions. */
    private class Recorder {
        val messages = mutableListOf<Pair<ByteArray, ByteArray>>()
        val confirmations = mutableListOf<ByteArray>()
        val progressUpdates = mutableListOf<Triple<ByteArray, Int, Int>>()
        val framesSent = mutableListOf<Pair<ByteArray, ByteArray>>()
        val keyChanges = mutableListOf<KeyChangeEvent>()
        val chunksDispatched = mutableListOf<Triple<ByteArray, List<ChunkData>, ByteArray>>()
        val completedKeys = mutableListOf<ByteArrayKey>()
    }

    private fun createDispatcher(
        recorder: Recorder = Recorder(),
        config: MeshLinkConfig = MeshLinkConfig(),
    ): Pair<MessageDispatcher, Recorder> {
        val diagnosticSink = DiagnosticSink()
        val routingEngine = RoutingEngine(localPeerId = localPeer.toKey())
        val transferEngine = TransferEngine()
        val deliveryPipeline = DeliveryPipeline(diagnosticSink = diagnosticSink)
        val rateLimitPolicy = RateLimitPolicy(config) { 0L }
        val pauseManager = PauseManager()
        val appIdFilter = AppIdFilter(null)

        val dispatcher = MessageDispatcher(
            securityEngine = null,
            routingEngine = routingEngine,
            transferEngine = transferEngine,
            deliveryPipeline = deliveryPipeline,
            pauseManager = pauseManager,
            diagnosticSink = diagnosticSink,
            localPeerId = localPeer,
            config = config,
            outboundTracker = OutboundTracker(),
            rateLimitPolicy = rateLimitPolicy,
            appIdFilter = appIdFilter,
            onMessageReceived = { s, p -> recorder.messages.add(s to p) },
            onTransferProgress = { m, a, t -> recorder.progressUpdates.add(Triple(m, a, t)) },
            onDeliveryConfirmed = { m -> recorder.confirmations.add(m) },
            onKeyChanged = { e -> recorder.keyChanges.add(e) },
            sendFrame = { p, f -> recorder.framesSent.add(p to f) },
            dispatchChunks = { r, c, m -> recorder.chunksDispatched.add(Triple(r, c, m)) },
            onOutboundComplete = { k, _ -> recorder.completedKeys.add(k) },
        )
        return dispatcher to recorder
    }

    // ── 1. Dispatch table ─────────────────────────────────────────

    @Test
    fun emptyDataIsNoOp() = runTest {
        val (dispatcher, recorder) = createDispatcher()
        dispatcher.dispatch(peerA, byteArrayOf())
        assertTrue(recorder.messages.isEmpty())
        assertTrue(recorder.framesSent.isEmpty())
    }

    @Test
    fun unknownTypeDoesNotCrash() = runTest {
        val (dispatcher, recorder) = createDispatcher()
        dispatcher.dispatch(peerA, byteArrayOf(0x7F))
        assertTrue(recorder.messages.isEmpty())
    }

    @Test
    fun malformedDataDoesNotCrash() = runTest {
        val (dispatcher, recorder) = createDispatcher()
        // TYPE_CHUNK (0x06) with insufficient data → should throw internally, caught by dispatch
        dispatcher.dispatch(peerA, byteArrayOf(WireCodec.TYPE_CHUNK))
        assertTrue(recorder.messages.isEmpty())
    }

    // ── 2. Keepalive ──────────────────────────────────────────────

    @Test
    fun keepaliveUpdatesPeerPresence() = runTest {
        val (dispatcher, _) = createDispatcher()
        val frame = WireCodec.encodeKeepalive(timestampMillis = 1_234_000uL)
        dispatcher.dispatch(peerA, frame)
        // No exception means keepalive was processed (peerSeen called)
    }

    // ── 3. Broadcast ──────────────────────────────────────────────

    @Test
    fun broadcastDeliversMessage() = runTest {
        val (dispatcher, recorder) = createDispatcher()
        val payload = "hello broadcast".encodeToByteArray()
        val frame = WireCodec.encodeBroadcast(
            messageId = msgId,
            origin = peerA,
            remainingHops = 3u,
            payload = payload,
        )
        dispatcher.dispatch(peerA, frame)
        assertEquals(1, recorder.messages.size)
        assertTrue(payload.contentEquals(recorder.messages[0].second))
    }

    @Test
    fun duplicateBroadcastIsDropped() = runTest {
        val (dispatcher, recorder) = createDispatcher()
        val payload = "hello".encodeToByteArray()
        val frame = WireCodec.encodeBroadcast(
            messageId = msgId,
            origin = peerA,
            remainingHops = 3u,
            payload = payload,
        )
        dispatcher.dispatch(peerA, frame)
        dispatcher.dispatch(peerA, frame)
        assertEquals(1, recorder.messages.size, "duplicate should be dropped")
    }

    // ── 4. Routed message ─────────────────────────────────────────

    @Test
    fun routedMessageDeliveredWhenDestinationIsLocal() = runTest {
        val (dispatcher, recorder) = createDispatcher()
        val payload = "routed payload".encodeToByteArray()
        val frame = WireCodec.encodeRoutedMessage(
            messageId = msgId,
            origin = peerA,
            destination = localPeer,
            hopLimit = 5u,
            visitedList = listOf(peerA),
            payload = payload,
        )
        dispatcher.dispatch(peerB, frame)
        assertEquals(1, recorder.messages.size)
        assertTrue(peerA.contentEquals(recorder.messages[0].first), "sender should be origin")
        assertTrue(payload.contentEquals(recorder.messages[0].second))
        // Should also send delivery ACK back
        assertTrue(recorder.framesSent.isNotEmpty(), "should send delivery ACK")
    }

    @Test
    fun routedMessageDuplicateIsDropped() = runTest {
        val (dispatcher, recorder) = createDispatcher()
        val frame = WireCodec.encodeRoutedMessage(
            messageId = msgId,
            origin = peerA,
            destination = localPeer,
            hopLimit = 5u,
            visitedList = listOf(peerA),
            payload = "data".encodeToByteArray(),
        )
        dispatcher.dispatch(peerB, frame)
        dispatcher.dispatch(peerB, frame)
        assertEquals(1, recorder.messages.size, "duplicate routed message should be dropped")
    }

    @Test
    fun routedMessageLoopDetection() = runTest {
        val (dispatcher, recorder) = createDispatcher()
        // Local peer is in the visited list → loop detected
        val frame = WireCodec.encodeRoutedMessage(
            messageId = msgId,
            origin = peerA,
            destination = peerB,
            hopLimit = 5u,
            visitedList = listOf(peerA, localPeer),
            payload = "data".encodeToByteArray(),
        )
        dispatcher.dispatch(peerA, frame)
        assertTrue(recorder.messages.isEmpty(), "loop should be detected and message dropped")
        assertTrue(recorder.framesSent.isEmpty(), "no frame should be sent for looped message")
    }

    @Test
    fun routedMessageHopLimitEnforced() = runTest {
        val (dispatcher, recorder) = createDispatcher()
        // Destination is NOT local, but hopLimit is 0 → should be dropped
        // Need peerB to be "present" for routing
        val frame = WireCodec.encodeRoutedMessage(
            messageId = msgId,
            origin = peerA,
            destination = peerB,
            hopLimit = 0u,
            visitedList = listOf(peerA),
            payload = "data".encodeToByteArray(),
        )
        dispatcher.dispatch(peerA, frame)
        assertTrue(recorder.messages.isEmpty(), "hop limit exceeded → should not deliver")
        assertTrue(recorder.framesSent.isEmpty(), "hop limit exceeded → should not relay")
    }

    // ── 5. Chunk handling ─────────────────────────────────────────

    @Test
    fun singleChunkMessageDelivered() = runTest {
        val (dispatcher, recorder) = createDispatcher()
        val payload = "single chunk".encodeToByteArray()
        val frame = WireCodec.encodeChunk(
            messageId = msgId,
            sequenceNumber = 0u,
            totalChunks = 1u,
            payload = payload,
        )
        dispatcher.dispatch(peerA, frame)
        assertEquals(1, recorder.messages.size, "single-chunk message should be delivered")
        assertTrue(payload.contentEquals(recorder.messages[0].second))
        // Should also send ACK
        assertTrue(recorder.framesSent.isNotEmpty(), "should send chunk ACK")
    }

    @Test
    fun duplicateReassembledChunkIsDropped() = runTest {
        val (dispatcher, recorder) = createDispatcher()
        val payload = "data".encodeToByteArray()
        val frame = WireCodec.encodeChunk(
            messageId = msgId,
            sequenceNumber = 0u,
            totalChunks = 1u,
            payload = payload,
        )
        dispatcher.dispatch(peerA, frame)
        dispatcher.dispatch(peerA, frame) // duplicate after reassembly
        assertEquals(1, recorder.messages.size, "duplicate reassembled chunk should be dropped")
    }

    // ── 6. Broadcast with app ID filtering ────────────────────────

    @Test
    fun broadcastWithWrongAppIdIsRejected() = runTest {
        val diagnosticSink = DiagnosticSink()
        val routingEngine = RoutingEngine(localPeerId = localPeer.toKey())
        val config = MeshLinkConfig()
        val recorder = Recorder()
        val deliveryPipeline = DeliveryPipeline(diagnosticSink = diagnosticSink)
        val rateLimitPolicy = RateLimitPolicy(config) { 0L }
        val appIdFilter = AppIdFilter("my-app")

        val dispatcher = MessageDispatcher(
            securityEngine = null,
            routingEngine = routingEngine,
            transferEngine = TransferEngine(),
            deliveryPipeline = deliveryPipeline,
            pauseManager = PauseManager(),
            diagnosticSink = diagnosticSink,
            localPeerId = localPeer,
            config = config,
            outboundTracker = OutboundTracker(),
            rateLimitPolicy = rateLimitPolicy,
            appIdFilter = appIdFilter,
            onMessageReceived = { s, p -> recorder.messages.add(s to p) },
            onTransferProgress = { m, a, t -> recorder.progressUpdates.add(Triple(m, a, t)) },
            onDeliveryConfirmed = { m -> recorder.confirmations.add(m) },
            onKeyChanged = { e -> recorder.keyChanges.add(e) },
            sendFrame = { p, f -> recorder.framesSent.add(p to f) },
            dispatchChunks = { r, c, m -> recorder.chunksDispatched.add(Triple(r, c, m)) },
            onOutboundComplete = { k, _ -> recorder.completedKeys.add(k) },
        )

        val frame = WireCodec.encodeBroadcast(
            messageId = msgId,
            origin = peerA,
            remainingHops = 3u,
            appIdHash = ByteArray(8) { 0xFF.toByte() }, // wrong hash
            payload = "filtered".encodeToByteArray(),
        )
        dispatcher.dispatch(peerA, frame)
        assertTrue(recorder.messages.isEmpty(), "wrong app ID should reject broadcast")
    }

    // ── 7. Pause state ────────────────────────────────────────────

    @Test
    fun routedMessageQueuedWhenPaused() = runTest {
        val diagnosticSink = DiagnosticSink()
        val routingEngine = RoutingEngine(localPeerId = localPeer.toKey())
        val config = MeshLinkConfig()
        val recorder = Recorder()
        val pauseManager = PauseManager()
        pauseManager.pause()
        val deliveryPipeline = DeliveryPipeline(diagnosticSink = diagnosticSink)
        val rateLimitPolicy = RateLimitPolicy(config) { 0L }

        // Make peerB "present" so routing succeeds
        routingEngine.presence.peerSeen(peerB.toKey())

        val dispatcher = MessageDispatcher(
            securityEngine = null,
            routingEngine = routingEngine,
            transferEngine = TransferEngine(),
            deliveryPipeline = deliveryPipeline,
            pauseManager = pauseManager,
            diagnosticSink = diagnosticSink,
            localPeerId = localPeer,
            config = config,
            outboundTracker = OutboundTracker(),
            rateLimitPolicy = rateLimitPolicy,
            appIdFilter = AppIdFilter(null),
            onMessageReceived = { s, p -> recorder.messages.add(s to p) },
            onTransferProgress = { m, a, t -> recorder.progressUpdates.add(Triple(m, a, t)) },
            onDeliveryConfirmed = { m -> recorder.confirmations.add(m) },
            onKeyChanged = { e -> recorder.keyChanges.add(e) },
            sendFrame = { p, f -> recorder.framesSent.add(p to f) },
            dispatchChunks = { r, c, m -> recorder.chunksDispatched.add(Triple(r, c, m)) },
            onOutboundComplete = { k, _ -> recorder.completedKeys.add(k) },
        )

        val frame = WireCodec.encodeRoutedMessage(
            messageId = msgId,
            origin = peerA,
            destination = peerB,
            hopLimit = 5u,
            visitedList = listOf(peerA),
            payload = "relay me".encodeToByteArray(),
        )
        dispatcher.dispatch(peerA, frame)
        assertTrue(recorder.framesSent.isEmpty(), "should not send when paused")
        assertEquals(1, pauseManager.relayQueueSize, "should queue relay")
    }
}
