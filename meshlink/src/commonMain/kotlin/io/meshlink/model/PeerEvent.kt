package io.meshlink.model

/**
 * Peer discovery and loss events emitted via [MeshLinkApi.peers].
 *
 * [Found] is emitted when a BLE neighbor is discovered; [Lost] when
 * a previously discovered neighbor is no longer reachable.
 */
sealed class PeerEvent {
    /** A new BLE neighbor was discovered with the given 12-byte [peerId]. */
    data class Found(val peerId: ByteArray) : PeerEvent() {
        override fun equals(other: Any?): Boolean =
            other is Found && peerId.contentEquals(other.peerId)

        override fun hashCode(): Int = peerId.contentHashCode()
    }

    /** A previously discovered BLE neighbor with [peerId] is no longer reachable. */
    data class Lost(val peerId: ByteArray) : PeerEvent() {
        override fun equals(other: Any?): Boolean =
            other is Lost && peerId.contentEquals(other.peerId)

        override fun hashCode(): Int = peerId.contentHashCode()
    }
}
