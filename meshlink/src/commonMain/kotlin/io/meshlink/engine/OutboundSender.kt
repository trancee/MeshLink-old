package io.meshlink.engine

import io.meshlink.config.MeshLinkConfig
import io.meshlink.crypto.SealResult
import io.meshlink.crypto.SecurityEngine
import io.meshlink.delivery.DeliveryPipeline
import io.meshlink.dispatch.OutboundTracker
import io.meshlink.model.MessageId
import io.meshlink.model.QueueReason
import io.meshlink.model.SendResult
import io.meshlink.model.TransferFailure
import io.meshlink.routing.RoutingEngine
import io.meshlink.transfer.TransferEngine
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.DeliveryOutcome
import io.meshlink.util.PayloadEnvelope
import io.meshlink.util.toKey
import io.meshlink.wire.MessagingCodec
import io.meshlink.wire.WireConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch

/**
 * Handles direct and routed outbound message sends.
 * Extracted from [MeshEngine] to reduce class size.
 */
internal class OutboundSender(
    private val outboundTracker: OutboundTracker,
    private val transferEngine: TransferEngine,
    private val routingEngine: RoutingEngine,
    private val deliveryPipeline: DeliveryPipeline,
    private val securityEngine: SecurityEngine?,
    private val payloadEnvelope: PayloadEnvelope,
    private val config: MeshLinkConfig,
    private val localPeerId: ByteArray,
    private val transport: TransportActions,
    private val transferFailures: MutableSharedFlow<TransferFailure>,
    private val emitHealthUpdate: () -> Unit,
    private val dispatchChunks: (CoroutineScope, ByteArray, List<io.meshlink.transfer.ChunkData>, ByteArray) -> Unit,
) {
    @Suppress("UnusedParameter")
    fun doDirectSend(
        scope: CoroutineScope,
        recipient: ByteArray,
        payload: ByteArray,
        priority: Byte = 0,
    ): Result<SendResult> {
        val messageId = MessageId.random().bytes
        val key = messageId.toKey()
        deliveryPipeline.registerOutbound(scope, key, config.deliveryTimeoutMillis) { expiredKey ->
            transferFailures.tryEmit(
                TransferFailure(MessageId.fromBytes(expiredKey.bytes), DeliveryOutcome.FAILED_DELIVERY_TIMEOUT)
            )
            transferEngine.removeOutbound(expiredKey)
            outboundTracker.removeRecipient(expiredKey)
            outboundTracker.removeNextHop(expiredKey)?.let { nextHop ->
                routingEngine.recordNextHopFailure(nextHop)
            }
        }

        val wirePayload = wrapAndSeal(recipient.toKey(), payload)
        val chunkSize = config.mtu - WireConstants.CHUNK_HEADER_SIZE_FIRST
        val handle = transferEngine.beginSend(key, messageId, wirePayload, chunkSize)
        if (handle == null) {
            // FIND-06: Return a queued result instead of an opaque exception.
            // Under POWER_SAVER the limit is 1, so bursts frequently hit this.
            // C1-FIX: Cancel the delivery deadline registered above — otherwise
            // the live timer emits a spurious TransferFailure for a message that
            // was never actually sent (it was queued).
            deliveryPipeline.cancelDeadline(key)
            return Result.success(
                SendResult.Queued(MessageId.fromBytes(messageId), QueueReason.TRANSFER_LIMIT)
            )
        }
        outboundTracker.registerRecipient(key, recipient)

        emitHealthUpdate()
        dispatchChunks(scope, recipient, handle.chunks, messageId)

        return Result.success(SendResult.Sent(MessageId.fromBytes(messageId)))
    }

    fun doRoutedSend(
        scope: CoroutineScope,
        destination: ByteArray,
        payload: ByteArray,
        nextHopId: ByteArrayKey,
        priority: Byte = 0,
    ): Result<SendResult> {
        val messageId = MessageId.random()
        val key = messageId.bytes.toKey()
        outboundTracker.registerNextHop(key, nextHopId)
        outboundTracker.registerExpectedAckRecipient(key, destination)

        val wirePayload = wrapAndSeal(destination.toKey(), payload)
        val encoded = MessagingCodec.encodeRoutedMessage(
            messageId = messageId.bytes,
            origin = localPeerId,
            destination = destination,
            hopLimit = config.maxHops,
            visitedList = if (config.visitedListEnabled) listOf(localPeerId) else emptyList(),
            payload = wirePayload,
            replayCounter = outboundTracker.advanceReplayCounter(),
            priority = priority,
        )
        scope.launch { transport.sendFrame(nextHopId.bytes, encoded) }
        return Result.success(SendResult.Sent(messageId))
    }

    private fun wrapAndSeal(recipientId: ByteArrayKey, payload: ByteArray): ByteArray {
        val envelopedPayload = payloadEnvelope.wrap(payload)
        return when (val sr = securityEngine?.seal(recipientId, envelopedPayload)) {
            is SealResult.Sealed -> sr.ciphertext
            else -> envelopedPayload
        }
    }
}
