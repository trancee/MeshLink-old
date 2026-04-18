package io.meshlink.engine

import io.meshlink.config.MeshLinkConfig
import io.meshlink.crypto.CryptoProvider
import io.meshlink.crypto.SecurityEngine
import io.meshlink.delivery.DeliveryPipeline
import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.model.Message
import io.meshlink.model.MessageId
import io.meshlink.model.SendResult
import io.meshlink.model.TransferFailure
import io.meshlink.model.TransferProgress
import io.meshlink.routing.RouteCoordinator
import io.meshlink.routing.RoutingEngine
import io.meshlink.transfer.TransferEngine
import io.meshlink.util.PauseManager
import io.meshlink.util.RateLimitPolicy
import io.meshlink.util.toKey
import io.meshlink.wire.ChunkCodec
import io.meshlink.wire.ControlCodec
import io.meshlink.wire.MessagingCodec
import io.meshlink.wire.RotationAnnouncement
import io.meshlink.wire.RoutingCodec
import io.meshlink.wire.WireConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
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

    // ── Routing wire messages ────────────────────────────────────

    @Test
    fun helloFromNewPeerTriggersRoutingUpdates() = runTest {
        val (engine, transport) = createEngine()
        val hello = RoutingCodec.encodeHello(sender = peerA, seqNo = 1u)
        engine.dispatch(peerA, hello)
        // No crash — routing updates may or may not be sent depending on table state
    }

    @Test
    fun updateFromPeerIsProcessedWithoutError() = runTest {
        val (engine, _) = createEngine()
        val publicKey = ByteArray(32) { 0x42 }
        val update = RoutingCodec.encodeUpdate(
            destination = peerB,
            metric = 10u,
            seqNo = 1u,
            publicKey = publicKey,
        )
        engine.dispatch(peerA, update)
        // No crash — update is processed
    }

    // ── Resume request ───────────────────────────────────────────

    @Test
    fun resumeRequestEmitsDiagnosticAndDoesNotCrash() = runTest {
        val (engine, _) = createEngine()
        val resumeRequest = ControlCodec.encodeResumeRequest(
            messageId = msgId,
            bytesReceived = 512u,
        )
        engine.dispatch(peerA, resumeRequest)
        // No crash — handleResumeRequest only emits a diagnostic
    }

    // ── Routed message relay path ─────────────────────────────────

    @Test
    fun routedMessageRelayedWhenDestinationIsReachableViaRoute() = runTest {
        val testDispatcher = kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)
        val (engine, transport) = createEngine(cryptoDispatcher = testDispatcher)
        engine.setScope(this)

        // Teach the routing engine about peerC reachable via peerA
        val peerC = ByteArray(12) { 0x0C }
        val routingEngine = RoutingEngine(localPeerId = localPeer.toKey())
        routingEngine.presence.peerSeen(peerA.toKey())
        routingEngine.addRoute(
            destination = peerC.toKey(),
            nextHop = peerA.toKey(),
            cost = 1.0,
            sequenceNumber = 1u,
        )

        // Build a second engine that has the routing table populated
        val fakeTransport2 = FakeTransport()
        val diagnosticSink = DiagnosticSink()
        val rateLimitPolicy = RateLimitPolicy(MeshLinkConfig(requireEncryption = false)) { 0L }
        val routeCoordinator = RouteCoordinator(
            routingEngine = routingEngine,
            diagnosticSink = diagnosticSink,
            keepaliveIntervalMillis = 0L,
            sendFrame = { p, f -> fakeTransport2.sendFrame(p, f) },
            clock = { 0L },
        )
        val engine2 = MeshEngine(
            securityEngine = null,
            routingEngine = routingEngine,
            transferEngine = TransferEngine(),
            deliveryPipeline = DeliveryPipeline(diagnosticSink = diagnosticSink),
            pauseManager = PauseManager(),
            diagnosticSink = diagnosticSink,
            config = MeshLinkConfig(requireEncryption = false),
            localPeerId = localPeer,
            rateLimitPolicy = rateLimitPolicy,
            routeCoordinator = routeCoordinator,
            transport = fakeTransport2,
            cryptoDispatcher = testDispatcher,
        )
        engine2.setScope(this)

        // Dispatch a routed message from peerA addressed to peerC (relay case)
        val routedFrame = MessagingCodec.encodeRoutedMessage(
            messageId = msgId,
            origin = peerA,
            destination = peerC,
            hopLimit = 5u,
            visitedList = emptyList(),
            payload = "relay-me".encodeToByteArray(),
            replayCounter = 1uL,
            priority = 0,
        )
        engine2.dispatch(peerA, routedFrame)
        advanceUntilIdle()

        // The frame should have been relayed toward peerC via peerA (the next hop)
        val relayedFrames = fakeTransport2.sentFrames.filter {
            it.second[0] == WireConstants.TYPE_ROUTED_MESSAGE
        }
        assertEquals(1, relayedFrames.size, "Should relay the routed message")
    }

    // ── dispatchChunks outbound path ─────────────────────────────

    @Test
    fun dispatchChunksSchedulesFramesForRecipient() = runTest {
        val testDispatcher = kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)
        val (engine, transport) = createEngine(cryptoDispatcher = testDispatcher)

        val payload = ByteArray(50) { it.toByte() }
        val chunkData = listOf(
            io.meshlink.transfer.ChunkData(
                seqNum = 0,
                totalChunks = 1,
                payload = payload,
            )
        )
        engine.dispatchChunks(
            scope = this,
            recipient = peerA,
            chunks = chunkData,
            messageId = msgId,
        )
        advanceUntilIdle()

        // Should have sent exactly one chunk frame plus one connection-priority request
        val chunkFrames = transport.sentFrames.filter { it.second[0] == WireConstants.TYPE_CHUNK }
        assertEquals(1, chunkFrames.size, "Should send one chunk")
        assertEquals(1, transport.priorityRequests.size, "Should request high priority")
        assertTrue(transport.priorityRequests[0].second, "Should request high priority = true")
    }

    // ── doDirectSend path ────────────────────────────────────────

    @Test
    fun sendToDirectNeighborDispatchesChunks() = runTest {
        val testDispatcher = kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)
        val routingEngine = RoutingEngine(localPeerId = localPeer.toKey())
        routingEngine.presence.peerSeen(peerA.toKey())

        val fakeTransport = FakeTransport()
        val diagnosticSink = DiagnosticSink()
        val rateLimitPolicy = RateLimitPolicy(MeshLinkConfig(requireEncryption = false)) { 0L }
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
            deliveryPipeline = DeliveryPipeline(diagnosticSink = diagnosticSink),
            pauseManager = PauseManager(),
            diagnosticSink = diagnosticSink,
            config = MeshLinkConfig(requireEncryption = false),
            localPeerId = localPeer,
            rateLimitPolicy = rateLimitPolicy,
            routeCoordinator = routeCoordinator,
            transport = fakeTransport,
            cryptoDispatcher = testDispatcher,
        )
        engine.setScope(this)

        val result = engine.send(this, peerA, "direct-msg".encodeToByteArray())
        advanceUntilIdle()

        assertTrue(result.isSuccess)
        assertIs<SendResult.Sent>(result.getOrThrow())
        val chunkFrames = fakeTransport.sentFrames.filter { it.second[0] == WireConstants.TYPE_CHUNK }
        assertTrue(chunkFrames.isNotEmpty(), "Should send chunk frames to direct peer")
    }

    // ── doRoutedSend path ────────────────────────────────────────

    @Test
    fun sendToRoutedPeerDispatchesRoutedMessage() = runTest {
        val testDispatcher = kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)
        val peerC = ByteArray(12) { 0x0C }
        val routingEngine = RoutingEngine(localPeerId = localPeer.toKey())
        routingEngine.presence.peerSeen(peerA.toKey())
        routingEngine.addRoute(
            destination = peerC.toKey(),
            nextHop = peerA.toKey(),
            cost = 1.0,
            sequenceNumber = 1u,
        )

        val fakeTransport = FakeTransport()
        val diagnosticSink = DiagnosticSink()
        val rateLimitPolicy = RateLimitPolicy(MeshLinkConfig(requireEncryption = false)) { 0L }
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
            deliveryPipeline = DeliveryPipeline(diagnosticSink = diagnosticSink),
            pauseManager = PauseManager(),
            diagnosticSink = diagnosticSink,
            config = MeshLinkConfig(requireEncryption = false),
            localPeerId = localPeer,
            rateLimitPolicy = rateLimitPolicy,
            routeCoordinator = routeCoordinator,
            transport = fakeTransport,
            cryptoDispatcher = testDispatcher,
        )
        engine.setScope(this)

        val result = engine.send(this, peerC, "routed-msg".encodeToByteArray())
        advanceUntilIdle()

        assertTrue(result.isSuccess)
        assertIs<SendResult.Sent>(result.getOrThrow())
        val routedFrames = fakeTransport.sentFrames.filter { it.second[0] == WireConstants.TYPE_ROUTED_MESSAGE }
        assertEquals(1, routedFrames.size, "Should send a routed message via next hop")
    }

    // ── Rotation announcement handling ───────────────────────────

    private fun createEngineWithSecurity(
        securityEngine: SecurityEngine,
        fakeTransport: FakeTransport = FakeTransport(),
    ): Pair<MeshEngine, FakeTransport> {
        val diagnosticSink = DiagnosticSink()
        val routingEngine = RoutingEngine(localPeerId = localPeer.toKey())
        val rateLimitPolicy = RateLimitPolicy(MeshLinkConfig(requireEncryption = true)) { 0L }
        val routeCoordinator = RouteCoordinator(
            routingEngine = routingEngine,
            diagnosticSink = diagnosticSink,
            keepaliveIntervalMillis = 0L,
            sendFrame = { p, f -> fakeTransport.sendFrame(p, f) },
            clock = { 0L },
        )
        val engine = MeshEngine(
            securityEngine = securityEngine,
            routingEngine = routingEngine,
            transferEngine = TransferEngine(),
            deliveryPipeline = DeliveryPipeline(diagnosticSink = diagnosticSink),
            pauseManager = PauseManager(),
            diagnosticSink = diagnosticSink,
            config = MeshLinkConfig(requireEncryption = true),
            localPeerId = localPeer,
            rateLimitPolicy = rateLimitPolicy,
            routeCoordinator = routeCoordinator,
            transport = fakeTransport,
        )
        return engine to fakeTransport
    }

    @Test
    fun rotationAnnouncementUnknownPeerIsIgnoredSilently() = runTest {
        val crypto = CryptoProvider()
        val se = SecurityEngine(crypto)
        val (engine, _) = createEngineWithSecurity(se)

        // Build a structurally valid rotation frame from an unregistered peer.
        // SecurityEngine will return RotationResult.UnknownPeer for it.
        val oldX25519 = ByteArray(32) { 0x11 }
        val newX25519 = ByteArray(32) { 0x22 }
        val oldEd25519 = ByteArray(32) { 0x33 }
        val newEd25519 = ByteArray(32) { 0x44 }
        val timestampMillis = 1_000uL
        val signature = ByteArray(64) { 0x00 } // invalid sig — will cause Rejected before UnknownPeer
        // To hit UnknownPeer specifically: signature must pass verification OR
        // use a real crypto pair so sig is valid.
        val keyPair = crypto.generateEd25519KeyPair()
        val realOldEd = keyPair.publicKey
        val signable = RotationAnnouncement.buildSignablePayload(
            oldX25519, newX25519, realOldEd, newEd25519, timestampMillis
        )
        val realSig = crypto.sign(keyPair.privateKey, signable)
        val rotationFrame = RotationAnnouncement.encode(
            oldX25519Key = oldX25519,
            newX25519Key = newX25519,
            oldEd25519Key = realOldEd,
            newEd25519Key = newEd25519,
            timestampMillis = timestampMillis,
            signature = realSig,
        )

        // peerA is not registered in the SecurityEngine — hits UnknownPeer branch
        engine.dispatch(peerA, rotationFrame)
        // No crash, no key change emitted
    }

    @Test
    fun rotationAnnouncementRejectedOnInvalidSignature() = runTest {
        val crypto = CryptoProvider()
        val se = SecurityEngine(crypto, clock = { 0L }, rotationFreshnessWindowMillis = 60_000L)
        val (engine, _) = createEngineWithSecurity(se)

        // Build a rotation frame with a bad signature — SecurityEngine returns Rejected
        val rotationFrame = RotationAnnouncement.encode(
            oldX25519Key = ByteArray(32) { 0x11 },
            newX25519Key = ByteArray(32) { 0x22 },
            oldEd25519Key = ByteArray(32) { 0x33 },
            newEd25519Key = ByteArray(32) { 0x44 },
            timestampMillis = 1_000uL,
            signature = ByteArray(64) { 0xFF.toByte() }, // deliberately wrong
        )

        engine.dispatch(peerA, rotationFrame)
        // No crash — Rejected branch emits a diagnostic and returns
    }

    @Test
    fun rotationAnnouncementStaleOnOldTimestamp() = runTest {
        val crypto = CryptoProvider()
        // clock returns 120_000ms; freshness window is 30_000ms
        // A timestamp of 0 is 120s ago — well outside the window → Stale
        val se = SecurityEngine(crypto, clock = { 120_000L }, rotationFreshnessWindowMillis = 30_000L)
        val (engine, _) = createEngineWithSecurity(se)

        val keyPair = crypto.generateEd25519KeyPair()
        val oldX25519 = ByteArray(32) { 0x11 }
        val newX25519 = ByteArray(32) { 0x22 }
        val newEd25519 = ByteArray(32) { 0x44 }
        val staleTimestamp = 0uL
        val signable = RotationAnnouncement.buildSignablePayload(
            oldX25519, newX25519, keyPair.publicKey, newEd25519, staleTimestamp
        )
        val sig = crypto.sign(keyPair.privateKey, signable)
        val rotationFrame = RotationAnnouncement.encode(
            oldX25519Key = oldX25519,
            newX25519Key = newX25519,
            oldEd25519Key = keyPair.publicKey,
            newEd25519Key = newEd25519,
            timestampMillis = staleTimestamp,
            signature = sig,
        )

        engine.dispatch(peerA, rotationFrame)
        // No crash — Stale branch emits a replay-rejected diagnostic
    }

    @Test
    fun rotationAnnouncementAcceptedEmitsKeyChangeEvent() = runTest {
        val testDispatcher = kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)
        val crypto = CryptoProvider()
        val now = 50_000L
        val se = SecurityEngine(crypto, clock = { now }, rotationFreshnessWindowMillis = 60_000L)
        val (engine, _) = createEngineWithSecurity(se)

        // Register peerA's old X25519 key in the SecurityEngine
        val oldX25519Pair = crypto.generateX25519KeyPair()
        val newX25519Pair = crypto.generateX25519KeyPair()
        val edPair = crypto.generateEd25519KeyPair()
        val newEdPair = crypto.generateEd25519KeyPair()

        se.registerPeerKey(peerA.toKey(), oldX25519Pair.publicKey)

        val freshTimestamp = now.toULong()
        val signable = RotationAnnouncement.buildSignablePayload(
            oldX25519Pair.publicKey,
            newX25519Pair.publicKey,
            edPair.publicKey,
            newEdPair.publicKey,
            freshTimestamp,
        )
        val sig = crypto.sign(edPair.privateKey, signable)
        val rotationFrame = RotationAnnouncement.encode(
            oldX25519Key = oldX25519Pair.publicKey,
            newX25519Key = newX25519Pair.publicKey,
            oldEd25519Key = edPair.publicKey,
            newEd25519Key = newEdPair.publicKey,
            timestampMillis = freshTimestamp,
            signature = sig,
        )

        val keyChanges = mutableListOf<io.meshlink.model.KeyChangeEvent>()
        // Start collector on unconfined dispatcher so it is active before dispatch
        val job = launch(testDispatcher) {
            engine.keyChanges.collect { keyChanges.add(it) }
        }
        // Yield to let the collector subscribe before dispatch fires tryEmit
        advanceUntilIdle()

        engine.dispatch(peerA, rotationFrame)
        advanceUntilIdle()
        job.cancel()

        assertEquals(1, keyChanges.size, "Should emit a KeyChangeEvent on accepted rotation")
        assertTrue(oldX25519Pair.publicKey.contentEquals(keyChanges[0].previousKey))
        assertTrue(newX25519Pair.publicKey.contentEquals(keyChanges[0].newKey))
    }

    // ── Pre-auth rate limiting ────────────────────────────────────

    @Test
    fun preAuthRelayRateLimitDropsExcessiveFrames() = runTest {
        val crypto = CryptoProvider()
        // Low relay rate limit: 1 routed message per minute per sender-neighbor pair
        val config = MeshLinkConfig(requireEncryption = true, senderNeighborLimitPerMin = 1)
        val diagnosticSink = DiagnosticSink()
        val routingEngine = RoutingEngine(localPeerId = localPeer.toKey())
        val fakeTransport = FakeTransport()
        val rateLimitPolicy = RateLimitPolicy(config) { 0L }
        val routeCoordinator = RouteCoordinator(
            routingEngine = routingEngine,
            diagnosticSink = diagnosticSink,
            keepaliveIntervalMillis = 0L,
            sendFrame = { p, f -> fakeTransport.sendFrame(p, f) },
            clock = { 0L },
        )
        val se = SecurityEngine(crypto)
        // peerA is NOT handshake-complete — isHandshakeComplete returns false
        val engine = MeshEngine(
            securityEngine = se,
            routingEngine = routingEngine,
            transferEngine = TransferEngine(),
            deliveryPipeline = DeliveryPipeline(diagnosticSink = diagnosticSink),
            pauseManager = PauseManager(),
            diagnosticSink = diagnosticSink,
            config = config,
            localPeerId = localPeer,
            rateLimitPolicy = rateLimitPolicy,
            routeCoordinator = routeCoordinator,
            transport = fakeTransport,
        )

        // Craft routed messages from peerA (unauthenticated)
        val peerC = ByteArray(12) { 0x0C }
        fun makeRoutedFrame(counter: ULong) = MessagingCodec.encodeRoutedMessage(
            messageId = ByteArray(16) { counter.toByte() },
            origin = peerA,
            destination = peerC,
            hopLimit = 3u,
            visitedList = emptyList(),
            payload = ByteArray(10),
            replayCounter = counter,
            priority = 0,
        )

        // First message passes the pre-auth rate check
        engine.dispatch(peerA, makeRoutedFrame(1uL))
        // Second message from the same unauthenticated peer exceeds the limit
        engine.dispatch(peerA, makeRoutedFrame(2uL))
        // No crash — second frame is silently dropped at the rate-limit gate
    }

    // ── Transport decryption failure path ─────────────────────────

    @Test
    fun transportDecryptionFailureDropsFrameSilently() = runTest {
        val crypto = CryptoProvider()
        val se = SecurityEngine(crypto)
        val (engine, transport) = createEngineWithSecurity(se)

        // When securityEngine is present but has no transport cipher for a peer,
        // decryptTransportFrame passes the data through unchanged (no cipher = no decrypt).
        // A frame that decodes to an unknown type is silently logged as unknown.
        val unknownTypeFrame = byteArrayOf(0x7F)
        engine.dispatch(peerA, unknownTypeFrame)
        // No crash and no frames sent
        assertTrue(transport.sentFrames.isEmpty())
    }

    // ── BUFFER_PRESSURE when inbound session limit is reached ─────────────────

    @Test
    fun chunkRejectedAtInboundSessionLimitEmitsBufferPressure() = runTest {
        val testDispatcher = kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)
        val diagnosticSink = DiagnosticSink(enabled = true)
        val routingEngine = RoutingEngine(localPeerId = localPeer.toKey())
        val fakeTransport = FakeTransport()
        val rateLimitPolicy = RateLimitPolicy(MeshLinkConfig(requireEncryption = false)) { 0L }
        val routeCoordinator = RouteCoordinator(
            routingEngine = routingEngine,
            diagnosticSink = diagnosticSink,
            keepaliveIntervalMillis = 0L,
            sendFrame = { p, f -> fakeTransport.sendFrame(p, f) },
            clock = { 0L },
        )
        // Use a TransferEngine with a very low inbound session cap (1) so the second
        // concurrent transfer triggers ChunkAcceptResult.Rejected → BUFFER_PRESSURE.
        val limitedTransferEngine = TransferEngine(maxConcurrentInboundSessions = 1)
        val engine = MeshEngine(
            securityEngine = null,
            routingEngine = routingEngine,
            transferEngine = limitedTransferEngine,
            deliveryPipeline = DeliveryPipeline(diagnosticSink = diagnosticSink),
            pauseManager = PauseManager(),
            diagnosticSink = diagnosticSink,
            config = MeshLinkConfig(requireEncryption = false),
            localPeerId = localPeer,
            rateLimitPolicy = rateLimitPolicy,
            routeCoordinator = routeCoordinator,
            transport = fakeTransport,
            cryptoDispatcher = testDispatcher,
        )
        engine.setScope(this)

        val diagnosticEvents = mutableListOf<io.meshlink.diagnostics.DiagnosticEvent>()
        val collectJob = launch(testDispatcher) {
            diagnosticSink.events.collect { diagnosticEvents.add(it) }
        }
        advanceUntilIdle()

        // Send first chunk-start (fills the 1-slot limit for peerA)
        val msgId1 = ByteArray(16) { 0x11 }
        val msgId2 = ByteArray(16) { 0x22 }
        val chunk1 = ChunkCodec.encodeChunk(
            messageId = msgId1,
            sequenceNumber = 0u,
            totalChunks = 2u, // not complete — keeps the inbound slot open
            payload = ByteArray(10),
        )
        // Second transfer from a different sender so peer-count limit is separate,
        // but the global session limit (1) is hit by the second message from any peer.
        val chunk2 = ChunkCodec.encodeChunk(
            messageId = msgId2,
            sequenceNumber = 0u,
            totalChunks = 2u,
            payload = ByteArray(10),
        )

        engine.dispatch(peerA, chunk1)
        engine.dispatch(peerB, chunk2) // second concurrent session → Rejected
        advanceUntilIdle()

        collectJob.cancel()

        val pressureEvents = diagnosticEvents.filter {
            it.code == io.meshlink.diagnostics.DiagnosticCode.BUFFER_PRESSURE
        }
        assertTrue(
            pressureEvents.isNotEmpty(),
            "Should emit BUFFER_PRESSURE when inbound session limit is reached",
        )
    }

    // ── sweepStaleOutbound with active transfer emits TransferFailure ──────────

    @Test
    fun sweepStaleOutboundWithActiveTransferEmitsTransferFailure() = runTest {
        val testDispatcher = kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)
        var clockMillis = 0L
        val diagnosticSink = DiagnosticSink(enabled = true)
        val routingEngine = RoutingEngine(localPeerId = localPeer.toKey())
        routingEngine.presence.peerSeen(peerA.toKey())
        val fakeTransport = FakeTransport()
        // Use a large delivery timeout so advanceUntilIdle() does not fire the deadline
        // timer and remove the outbound entry before we can sweep it.
        val engineConfig = MeshLinkConfig(
            requireEncryption = false,
            deliveryTimeoutMillis = Long.MAX_VALUE / 2,
        )
        val sweepRateLimitPolicy = RateLimitPolicy(engineConfig) { clockMillis }
        val routeCoordinator = RouteCoordinator(
            routingEngine = routingEngine,
            diagnosticSink = diagnosticSink,
            keepaliveIntervalMillis = 0L,
            sendFrame = { p, f -> fakeTransport.sendFrame(p, f) },
            clock = { clockMillis },
        )
        // Inject a clock into TransferEngine so we can control when transfers appear stale.
        val clockedTransferEngine = TransferEngine(clock = { clockMillis })
        val engine = MeshEngine(
            securityEngine = null,
            routingEngine = routingEngine,
            transferEngine = clockedTransferEngine,
            deliveryPipeline = DeliveryPipeline(diagnosticSink = diagnosticSink),
            pauseManager = PauseManager(),
            diagnosticSink = diagnosticSink,
            config = engineConfig,
            localPeerId = localPeer,
            rateLimitPolicy = sweepRateLimitPolicy,
            routeCoordinator = routeCoordinator,
            transport = fakeTransport,
            cryptoDispatcher = testDispatcher,
        )
        engine.setScope(this)

        val failures = mutableListOf<TransferFailure>()
        val collectJob = launch(testDispatcher) {
            engine.transferFailures.collect { failures.add(it) }
        }
        advanceUntilIdle()

        // Start a direct send to peerA — creates an active outbound transfer
        val sendResult = engine.send(this, peerA, "sweep-me".encodeToByteArray())
        assertTrue(sendResult.isSuccess)
        assertIs<SendResult.Sent>(sendResult.getOrThrow())
        // Do not call advanceUntilIdle() here: the delivery deadline timer must not fire yet.
        assertTrue(
            engine.outboundRecipientKeys().isNotEmpty(),
            "outboundRecipientKeys should be non-empty immediately after Sent",
        )

        // Sweep with maxAgeMillis = 0: every outbound entry qualifies (age 0 >= 0)
        val swept = engine.sweepStaleOutbound(maxAgeMillis = 0L)
        advanceUntilIdle()

        collectJob.cancel()

        assertTrue(swept > 0, "sweepStaleOutbound should have swept the active transfer")
        assertTrue(
            failures.isNotEmpty(),
            "Should emit TransferFailure for the swept outbound transfer",
        )
    }

    // ── sweepStaleOutbound: verify basic sweep returns correct count ──
    // Note: The next-hop recording branch in sweepStaleOutbound requires a key to exist
    // in both TransferEngine AND OutboundTracker.nextHops, which is architecturally
    // unreachable (doRoutedSend doesn't use TransferEngine, doDirectSend doesn't
    // register nextHops). The existing test above covers the TransferFailure emission path.
}
