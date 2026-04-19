package io.meshlink.model

import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName

/**
 * Peer discovery and loss events emitted via [MeshLinkApi.peers].
 *
 * [Found] is emitted when a BLE neighbor is discovered; [Lost] when
 * a previously discovered neighbor is no longer reachable.
 */
@OptIn(ExperimentalObjCName::class)
sealed class PeerEvent {
    /** A new BLE neighbor was discovered with the given 12-byte [peerId]. */
    @ObjCName("MeshLinkPeerFound")
    data class Found(val peerId: ByteArray) : PeerEvent() {
        override fun equals(other: Any?): Boolean =
            other is Found && peerId.contentEquals(other.peerId)

        override fun hashCode(): Int = peerId.contentHashCode()
    }

    /** A previously discovered BLE neighbor with [peerId] is no longer reachable. */
    @ObjCName("MeshLinkPeerLost")
    data class Lost(val peerId: ByteArray) : PeerEvent() {
        override fun equals(other: Any?): Boolean =
            other is Lost && peerId.contentEquals(other.peerId)

        override fun hashCode(): Int = peerId.contentHashCode()
    }
}
