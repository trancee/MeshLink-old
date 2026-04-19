package io.meshlink.model

import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName

/**
 * An inbound unicast or broadcast message received from the mesh.
 *
 * Emitted via [MeshLinkApi.messages]. The [senderId] is the 12-byte
 * peer ID of the originator (not the relay hop).
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName("MeshLinkMessage")
data class Message(
    val senderId: ByteArray,
    val payload: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Message) return false
        return senderId.contentEquals(other.senderId) && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int = 31 * senderId.contentHashCode() + payload.contentHashCode()
}
