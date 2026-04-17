package io.meshlink.model

import io.meshlink.util.DeliveryOutcome

/**
 * Emitted via [MeshLinkApi.transferFailures] when a message transfer
 * fails, carrying the message ID and the [DeliveryOutcome] reason.
 */
data class TransferFailure(
    val messageId: MessageId,
    val reason: DeliveryOutcome,
)
