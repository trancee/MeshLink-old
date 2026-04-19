package io.meshlink.crypto

import io.meshlink.wire.getUShortBE
import io.meshlink.wire.putUShortBE

/**
 * Payload carried inside Noise XX handshake messages
 * for protocol version negotiation, capability exchange, and identity binding.
 *
 * Legacy format (5 bytes, big-endian):
 *   [0..1] protocolVersion  (UShort)
 *   [2]    capabilityFlags  (UByte, bit 0 = L2CAP support)
 *   [3..4] l2capPsm         (UShort, 0 if not supported)
 *
 * Extended format (37 bytes, for Ed25519 broadcast key binding):
 *   [0..4] (legacy format as above)
 *   [5..36] ed25519PublicKey (32 bytes)
 *
 * Peers supporting broadcast key binding send the 37-byte extended format.
 * Legacy peers send only 5 bytes. Decoders accept both formats.
 */
internal data class HandshakePayload(
    val protocolVersion: UShort,
    val capabilityFlags: UByte,
    val l2capPsm: UShort,
    val ed25519PublicKey: ByteArray? = null,
) {
    fun encode(): ByteArray {
        val size = if (ed25519PublicKey != null) EXTENDED_SIZE else LEGACY_SIZE
        val data = ByteArray(size)
        data.putUShortBE(0, protocolVersion)
        data[2] = capabilityFlags.toByte()
        data.putUShortBE(3, l2capPsm)
        if (ed25519PublicKey != null) {
            ed25519PublicKey.copyInto(data, destinationOffset = 5)
        }
        return data
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HandshakePayload) return false
        if (protocolVersion != other.protocolVersion) return false
        if (capabilityFlags != other.capabilityFlags) return false
        if (l2capPsm != other.l2capPsm) return false
        if (ed25519PublicKey != null && other.ed25519PublicKey != null) {
            return ed25519PublicKey.contentEquals(other.ed25519PublicKey)
        }
        return ed25519PublicKey === other.ed25519PublicKey // both null
    }

    override fun hashCode(): Int {
        var result = protocolVersion.hashCode()
        result = 31 * result + capabilityFlags.hashCode()
        result = 31 * result + l2capPsm.hashCode()
        result = 31 * result + (ed25519PublicKey?.contentHashCode() ?: 0)
        return result
    }

    companion object {
        const val LEGACY_SIZE = 5
        const val ED25519_KEY_SIZE = 32
        const val EXTENDED_SIZE = LEGACY_SIZE + ED25519_KEY_SIZE
        const val CAP_L2CAP: UByte = 0x01u

        /** Kept for backward compat — equivalent to [LEGACY_SIZE]. */
        const val SIZE = LEGACY_SIZE

        fun decode(data: ByteArray): HandshakePayload {
            require(data.size >= LEGACY_SIZE) { "Handshake payload too short: ${data.size} < $LEGACY_SIZE" }
            val version = data.getUShortBE(0)
            val caps = data[2].toUByte()
            val psm = data.getUShortBE(3)
            val ed25519Key = if (data.size >= EXTENDED_SIZE) {
                data.copyOfRange(5, 37)
            } else {
                null
            }
            return HandshakePayload(version, caps, psm, ed25519Key)
        }
    }
}
