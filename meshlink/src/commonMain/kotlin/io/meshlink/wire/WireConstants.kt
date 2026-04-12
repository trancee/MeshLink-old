package io.meshlink.wire

/**
 * Shared wire-protocol size constants.
 *
 * Canonical definitions for field sizes used across all wire codecs.
 * Sub-codecs ([ChunkCodec], [ControlCodec], [RoutingCodec], [MessagingCodec])
 * reference these instead of declaring their own private copies (DRY).
 */
internal object WireConstants {
    /** Truncated SHA-256 peer identifier — 12 bytes (96-bit collision resistance). */
    const val PEER_ID_SIZE = 12

    /** CSPRNG message identifier — 16 bytes (128-bit entropy). */
    const val MESSAGE_ID_SIZE = 16

    /** Ed25519 signature — 64 bytes. */
    const val ED25519_SIG_SIZE = 64

    /** Ed25519 public key — 32 bytes. */
    const val ED25519_PUB_KEY_SIZE = 32

    /** Application ID hash (FNV-1a-64 truncated) — 8 bytes. */
    const val APP_ID_HASH_SIZE = 8

    /** Minimum Noise K sealed payload size: 32B ephemeral pubkey + 16B AEAD tag. */
    const val MIN_SEALED_SIZE = 48
}
