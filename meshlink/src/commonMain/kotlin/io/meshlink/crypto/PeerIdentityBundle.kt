package io.meshlink.crypto

import io.meshlink.util.constantTimeEquals

/**
 * Pinned identity material for a single remote peer.
 *
 * After a Noise XX handshake completes, MeshLink pins both the X25519
 * transport key (used for E2E encryption) and the Ed25519 broadcast/ACK
 * signing key (carried in the expanded handshake payload). Subsequent
 * broadcasts, delivery ACKs, and rotation announcements are validated
 * against the pinned bundle — not against attacker-supplied keys.
 *
 * @property x25519Key The peer's X25519 static public key (from Noise XX).
 * @property ed25519Key The peer's Ed25519 signing public key (from handshake payload),
 *                      or null if the peer used a legacy 5-byte handshake payload.
 */
internal data class PeerIdentityBundle(
    val x25519Key: ByteArray,
    val ed25519Key: ByteArray?,
) {
    /** True when the peer's Ed25519 broadcast key is pinned and trusted. */
    val hasBroadcastKeyTrust: Boolean get() = ed25519Key != null

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PeerIdentityBundle) return false
        if (!x25519Key.constantTimeEquals(other.x25519Key)) return false
        if (ed25519Key == null && other.ed25519Key == null) return true
        if (ed25519Key == null || other.ed25519Key == null) return false
        return ed25519Key.constantTimeEquals(other.ed25519Key)
    }

    override fun hashCode(): Int {
        var result = x25519Key.contentHashCode()
        result = 31 * result + (ed25519Key?.contentHashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "PeerIdentityBundle(x25519=${x25519Key.size}B, ed25519=${ed25519Key?.size ?: "null"}B)"
}
