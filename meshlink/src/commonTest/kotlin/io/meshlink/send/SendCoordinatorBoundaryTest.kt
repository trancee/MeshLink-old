package io.meshlink.send

import io.meshlink.config.MeshLinkConfig
import io.meshlink.crypto.SecurityEngine
import io.meshlink.delivery.DeliveryPipeline
import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.dispatch.OutboundTracker
import io.meshlink.model.Message
import io.meshlink.model.MessageId
import io.meshlink.model.QueueReason
import io.meshlink.model.SendResult
import io.meshlink.model.TransferFailure
import io.meshlink.routing.RouteCoordinator
import io.meshlink.routing.RoutingEngine
import io.meshlink.transfer.TransferEngine
import io.meshlink.util.AppIdFilter
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.PauseManager
import io.meshlink.util.PayloadEnvelope
import io.meshlink.util.RateLimitPolicy
import io.meshlink.util.toKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Boundary tests for [SendCoordinator]. Tests observable outcomes through
 * the public send/broadcast interface without reaching into internal
 * policy chains or engine state.
 */
class SendCoordinatorBoundaryTest {

    private val localPeerId = ByteArray(12) { 0xAA.toByte() }
    private val remotePeerId = ByteArray(12) { 0xBB.toByte() }

    private val sentFrames = mutableListOf<Pair<String, ByteArray>>()
    private val emittedFailures = mutableListOf<TransferFailure>()
    private val emittedMessages = mutableListOf<Message>()

    private fun buildCoordinator(
        config: MeshLinkConfig = MeshLinkConfig(requireEncryption = false),
        pauseManager: PauseManager = PauseManager(),
    ): SendCoordinator {
        val routingEngine = RoutingEngine(localPeerId = localPeerId.toKey())
        val transferEngine = TransferEngine()
        val diagnosticSink = DiagnosticSink(enabled = false)
        val deliveryPipeline = DeliveryPipeline(diagnosticSink = diagnosticSink)
        val outboundTracker = OutboundTracker()
        val rateLimitPolicy = RateLimitPolicy(config)
        val routeCoordinator = RouteCoordinator(
            routingEngine = routingEngine,
            diagnosticSink = diagnosticSink,
            keepaliveIntervalMillis = 0L,
            sendFrame = { peerId, frame -> sentFrames.add(peerId.toKey().toString() to frame) },
            clock = { 0L },
        )

        // Make remote peer known and routable
        routingEngine.presence.peerSeen(remotePeerId.toKey())

        val sendPolicyChain = SendPolicyChain(
            bufferCapacity = config.bufferCapacity,
            localPeerId = localPeerId,
            isPaused = { pauseManager.isPaused },
            checkSendRate = { rateLimitPolicy.checkSend(it) },
            checkCircuitBreaker = { rateLimitPolicy.checkCircuitBreaker() },
            resolveNextHop = { routingEngine.resolveNextHop(it) },
            peerPublicKey = null, // no crypto
        )

        val broadcastPolicyChain = BroadcastPolicyChain(
            bufferCapacity = config.bufferCapacity,
            checkBroadcastRate = { rateLimitPolicy.checkBroadcast() },
            signData = null,
            appIdHash = ByteArray(8),
            localPeerId = localPeerId,
            markAsSeen = { routingEngine.isDuplicate(it) },
        )

        return SendCoordinator(
            sendPolicyChain = sendPolicyChain,
            broadcastPolicyChain = broadcastPolicyChain,
            transferEngine = transferEngine,
            outboundTracker = outboundTracker,
            deliveryPipeline = deliveryPipeline,
            routingEngine = routingEngine,
            routeCoordinator = routeCoordinator,
            pauseManager = pauseManager,
            payloadEnvelope = PayloadEnvelope(
                compressor = null,
                compressionMinBytes = 128,
                compressionEnabled = false,
            ),
            securityEngine = null,
            diagnosticSink = diagnosticSink,
            config = config,
            localPeerId = localPeerId,
            transportSend = { peerId, frame -> sentFrames.add(peerId.toKey().toString() to frame) },
            emitFailure = { emittedFailures.add(it) },
            emitMessage = { emittedMessages.add(it) },
            onBufferPressure = {},
            requestHighPriority = {},
        )
    }

    @Test
    fun sendToDirectNeighborReturnsSent() = runTest {
        val coordinator = buildCoordinator()
        val scope = CoroutineScope(Dispatchers.Default)

        val result = coordinator.send(scope, remotePeerId, "hello".encodeToByteArray())

        assertTrue(result.isSuccess)
        assertTrue(result.getOrNull() is SendResult.Sent)
    }

    @Test
    fun sendToSelfReturnsLoopback() = runTest {
        val coordinator = buildCoordinator()
        val scope = CoroutineScope(Dispatchers.Default)

        val result = coordinator.send(scope, localPeerId, "echo".encodeToByteArray())

        assertTrue(result.isSuccess)
        assertTrue(result.getOrNull() is SendResult.Sent)
    }

    @Test
    fun sendWhilePausedReturnsQueued() = runTest {
        val pauseManager = PauseManager()
        pauseManager.pause()
        val coordinator = buildCoordinator(pauseManager = pauseManager)
        val scope = CoroutineScope(Dispatchers.Default)

        val result = coordinator.send(scope, remotePeerId, "deferred".encodeToByteArray())

        assertTrue(result.isSuccess)
        val sendResult = result.getOrNull()
        assertTrue(sendResult is SendResult.Queued)
        assertEquals(QueueReason.PAUSED, (sendResult as SendResult.Queued).reason)
    }

    @Test
    fun broadcastReturnsMessageId() = runTest {
        val coordinator = buildCoordinator()
        val scope = CoroutineScope(Dispatchers.Default)

        val result = coordinator.broadcast(scope, "alert".encodeToByteArray(), 2u, priority = 0)

        assertTrue(result.isSuccess)
        val messageId = result.getOrNull()
        assertTrue(messageId != null)
    }

    @Test
    fun sendOversizedPayloadFails() = runTest {
        val config = MeshLinkConfig(
            maxMessageSize = 100,
            bufferCapacity = 100,
            requireEncryption = false,
        )
        val coordinator = buildCoordinator(config = config)
        val scope = CoroutineScope(Dispatchers.Default)

        val bigPayload = ByteArray(200) { 0x42 }
        val result = coordinator.send(scope, remotePeerId, bigPayload)

        assertTrue(result.isFailure)
    }
}
