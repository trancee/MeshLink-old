package io.meshlink.model

import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName

/**
 * Progress update for a chunked message transfer, emitted via
 * [MeshLinkApi.transferProgress].
 *
 * [fraction] provides a 0.0–1.0 completion ratio derived from
 * [chunksAcked] / [totalChunks].
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName("MeshLinkTransferProgress")
data class TransferProgress(
    val messageId: MessageId,
    val chunksAcked: Int,
    val totalChunks: Int,
) {
    val fraction: Float get() = if (totalChunks == 0) 1f else chunksAcked.toFloat() / totalChunks
}
