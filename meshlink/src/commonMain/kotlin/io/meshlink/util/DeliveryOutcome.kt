package io.meshlink.util

import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName

/**
 * Terminal outcome of a message delivery attempt.
 *
 * [CONFIRMED] indicates the recipient acknowledged the message.
 * All `FAILED_*` variants describe specific failure reasons exposed
 * via [MeshLinkApi.transferFailures].
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName("MeshLinkDeliveryOutcome")
enum class DeliveryOutcome {
    CONFIRMED,
    FAILED_NO_ROUTE,
    FAILED_HOP_LIMIT,
    FAILED_ACK_TIMEOUT,
    FAILED_BUFFER_FULL,
    FAILED_PEER_OFFLINE,
    FAILED_DELIVERY_TIMEOUT,
}
