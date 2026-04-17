package io.meshlink.send

import io.meshlink.crypto.SignedPayload
import io.meshlink.model.MessageId
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.RateLimitResult
import io.meshlink.util.toKey
import io.meshlink.wire.MessagingCodec

/** Must match the wire format peer ID size in MessagingCodec. */
private const val WIRE_PEER_ID_SIZE = 12

/** Outcome of the broadcast send policy evaluation. */
internal sealed interface BroadcastDecision {
    /** Outbound buffer is full; broadcast rejected. */
    data object BufferFull : BroadcastDecision

    /** Broadcast rate limit exceeded. */
    data object RateLimited : BroadcastDecision

    /** Broadcast accepted; [encodedFrame] is ready to flood to all peers. */
    data class Proceed(
        val encodedFrame: ByteArray,
        val messageId: ByteArray,
    ) : BroadcastDecision {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Proceed) return false
            return encodedFrame.contentEquals(other.encodedFrame) &&
                messageId.contentEquals(other.messageId)
        }

        override fun hashCode(): Int {
            var result = encodedFrame.contentHashCode()
            result = 31 * result + messageId.contentHashCode()
            return result
        }
    }
}

/**
 * Pure pre-flight evaluator for broadcast sends. Mirrors [SendPolicyChain]
 * for the broadcast path: validates capacity and rate limits, then constructs
 * a signed, encoded frame ready to flood to all peers.
 *
 * Dependencies are injected as function types so the chain is testable
 * without constructing full engine graphs.
 */
internal class BroadcastPolicyChain(
    private val bufferCapacity: Int,
    private val checkBroadcastRate: () -> RateLimitResult,
    private val signData: ((ByteArray) -> SignedPayload?)?,
    private val appIdHash: ByteArray,
    private val localPeerId: ByteArray,
    private val markAsSeen: (ByteArrayKey) -> Unit = {},
    private val generateMessageId: () -> ByteArray = { MessageId.random().bytes },
) {
    fun evaluate(payload: ByteArray, maxHops: UByte, priority: Byte = 0): BroadcastDecision {
        if (payload.size > bufferCapacity) return BroadcastDecision.BufferFull

        if (checkBroadcastRate() is RateLimitResult.Limited) return BroadcastDecision.RateLimited

        val msgIdBytes = generateMessageId()

        // Sign broadcast content (remainingHops excluded — relays decrement it).
        // Pad origin to wire-format PEER_ID_SIZE to match what the receiver reconstructs
        // from the decoded broadcast (the wire codec always reads/writes 12-byte origins).
        val wireOrigin = localPeerId.copyOf(WIRE_PEER_ID_SIZE)
        val signedData = msgIdBytes + wireOrigin + appIdHash + payload
        val signed = signData?.invoke(signedData)
        val signature = signed?.signature ?: ByteArray(0)

        val encodedFrame = MessagingCodec.encodeBroadcast(
            messageId = msgIdBytes,
            origin = wireOrigin,
            remainingHops = maxHops,
            appIdHash = appIdHash,
            payload = payload,
            signature = signature,
            signerPublicKey = signed?.signerPublicKey ?: ByteArray(0),
            priority = priority,
        )

        // Mark as seen so we don't deliver our own broadcast back
        markAsSeen(msgIdBytes.toKey())

        return BroadcastDecision.Proceed(encodedFrame, msgIdBytes)
    }
}
