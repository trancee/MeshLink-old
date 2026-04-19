package io.meshlink.model

import io.meshlink.util.DeliveryOutcome
import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName

/**
 * Emitted via [MeshLinkApi.transferFailures] when a message transfer
 * fails, carrying the message ID and the [DeliveryOutcome] reason.
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName("MeshLinkTransferFailure")
data class TransferFailure(
    val messageId: MessageId,
    val reason: DeliveryOutcome,
)
