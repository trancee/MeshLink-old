package io.meshlink.model

import io.meshlink.util.constantTimeEquals
import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName

/**
 * Emitted via [MeshLinkApi.keyChanges] when a peer rotates their
 * Ed25519 identity key, carrying both the previous and new public keys.
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName("MeshLinkKeyChangeEvent")
data class KeyChangeEvent(
    val peerId: ByteArray,
    val previousKey: ByteArray,
    val newKey: ByteArray,
) {
    // Constant-time on key fields: prevents timing side-channel leaks
    // about key material. The peerId is not secret so contentEquals is fine.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is KeyChangeEvent) return false
        return peerId.contentEquals(other.peerId) &&
            previousKey.constantTimeEquals(other.previousKey) &&
            newKey.constantTimeEquals(other.newKey)
    }

    override fun hashCode(): Int {
        var result = peerId.contentHashCode()
        result = 31 * result + previousKey.contentHashCode()
        result = 31 * result + newKey.contentHashCode()
        return result
    }
}
