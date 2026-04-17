package io.meshlink.crypto

import io.meshlink.util.constantTimeEquals

/**
 * Trust model for peer identity verification.
 *
 * - [STRICT] — reject messages from peers whose key has changed
 *   until the new key is explicitly re-pinned via [MeshLinkApi.repinKey].
 * - [SOFT_REPIN] — automatically accept key changes (Trust-On-First-Discover).
 */
enum class TrustMode { STRICT, SOFT_REPIN }

/** Outcome of verifying a peer's public key against the trust store. */
sealed interface VerifyResult {
    /** The peer was not previously known; its key has been pinned. */
    data object FirstSeen : VerifyResult

    /** The peer's key matches the pinned key. */
    data object Trusted : VerifyResult

    /** The peer presented a different key than the one pinned. */
    data class KeyChanged(val previousKey: ByteArray) : VerifyResult {
        // Constant-time: prevents timing side-channel leaks about key material.
        override fun equals(other: Any?): Boolean =
            other is KeyChanged && constantTimeEquals(previousKey, other.previousKey)

        override fun hashCode(): Int = previousKey.contentHashCode()
    }
}

/**
 * TOFU (Trust-On-First-Discover) key-pinning store.
 *
 * Pins each peer's Ed25519 public key on first encounter and verifies
 * subsequent presentations against the pinned value. Behaviour on key
 * change depends on [TrustMode].
 */
class TrustStore private constructor(val mode: TrustMode, private val pins: MutableMap<String, ByteArray>) {

    constructor(mode: TrustMode = TrustMode.STRICT) : this(mode, mutableMapOf())

    fun verify(peerId: String, publicKey: ByteArray): VerifyResult {
        val pinned = pins[peerId]
        if (pinned == null) {
            pins[peerId] = publicKey.copyOf()
            return VerifyResult.FirstSeen
        }
        // Security: constant-time comparison prevents timing side-channel leaks
        // about stored peer keys.
        if (constantTimeEquals(pinned, publicKey)) {
            return VerifyResult.Trusted
        }
        return when (mode) {
            TrustMode.STRICT -> VerifyResult.KeyChanged(pinned.copyOf())
            TrustMode.SOFT_REPIN -> {
                pins[peerId] = publicKey.copyOf()
                VerifyResult.FirstSeen
            }
        }
    }

    fun repin(peerId: String, publicKey: ByteArray) {
        pins[peerId] = publicKey.copyOf()
    }

    data class Snapshot(val mode: TrustMode, val pins: Map<String, ByteArray>) {
        // Constant-time: prevents timing side-channel leaks about pinned key material.
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Snapshot) return false
            if (mode != other.mode) return false
            if (pins.size != other.pins.size) return false
            return pins.all { (k, v) ->
                val otherV = other.pins[k] ?: return false
                constantTimeEquals(v, otherV)
            }
        }

        override fun hashCode(): Int {
            var result = mode.hashCode()
            result = 31 * result + pins.entries.fold(0) { acc, (k, v) ->
                acc + k.hashCode() * 31 + v.contentHashCode()
            }
            return result
        }
    }

    fun snapshot(): Snapshot = Snapshot(mode, pins.mapValues { it.value.copyOf() })

    companion object {
        fun restore(snapshot: Snapshot): TrustStore =
            TrustStore(snapshot.mode, snapshot.pins.mapValues { it.value.copyOf() }.toMutableMap())
    }
}
