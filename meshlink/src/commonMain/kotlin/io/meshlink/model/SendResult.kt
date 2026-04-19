package io.meshlink.model

import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName

/**
 * Result of a [MeshLinkApi.send] call, indicating whether the message
 * was sent immediately or queued for deferred delivery.
 */
@OptIn(ExperimentalObjCName::class)
sealed interface SendResult {
    /** The message ID assigned to this send operation. */
    val messageId: MessageId

    /** Message was accepted and transmission has started (direct or routed). */
    @ObjCName("MeshLinkSendResultSent")
    data class Sent(override val messageId: MessageId) : SendResult

    /** Message was queued for deferred delivery. */
    @ObjCName("MeshLinkSendResultQueued")
    data class Queued(override val messageId: MessageId, val reason: QueueReason) : SendResult
}

/** Why a message was queued instead of sent immediately. */
@OptIn(ExperimentalObjCName::class)
@ObjCName("MeshLinkQueueReason")
enum class QueueReason {
    /** The mesh is paused — message will be sent on [MeshLinkApi.resume]. */
    PAUSED,

    /** No route exists to the destination — message will be sent when a route is discovered. */
    ROUTE_PENDING,

    /** Concurrent transfer limit reached — message will be sent when a slot opens. (FIND-06) */
    TRANSFER_LIMIT,
}
