package io.meshlink.model

/**
 * Emitted via [MeshLinkApi.keyChanges] when a peer rotates their
 * Ed25519 identity key, carrying both the previous and new public keys.
 */
data class KeyChangeEvent(
    val peerId: ByteArray,
    val previousKey: ByteArray,
    val newKey: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is KeyChangeEvent) return false
        return peerId.contentEquals(other.peerId) &&
            previousKey.contentEquals(other.previousKey) &&
            newKey.contentEquals(other.newKey)
    }

    override fun hashCode(): Int {
        var result = peerId.contentHashCode()
        result = 31 * result + previousKey.contentHashCode()
        result = 31 * result + newKey.contentHashCode()
        return result
    }
}
