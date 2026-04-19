package io.meshlink.wire

/**
 * Shared wire-protocol constants: field sizes, message type codes, and
 * chunk header sizes.
 *
 * Canonical definitions used across all wire codecs and the dispatch layer.
 */
internal object WireConstants {
    /** Truncated SHA-256 peer identifier — 12 bytes (96-bit collision resistance). */
    const val PEER_ID_SIZE = 12

    /** Public peer ID size alias for callers outside the wire package. */
    const val PEER_ID_BYTES = PEER_ID_SIZE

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

    // ── Message type codes ──────────────────────────────────────

    // Connection & Control (0x00–0x02)
    const val TYPE_HANDSHAKE: Byte = 0x00
    const val TYPE_KEEPALIVE: Byte = 0x01
    const val TYPE_ROTATION: Byte = 0x02

    // Routing (0x03–0x04) — Babel Hello/Update
    const val TYPE_HELLO: Byte = 0x03
    const val TYPE_UPDATE: Byte = 0x04

    // Data Transfer (0x05–0x08)
    const val TYPE_CHUNK: Byte = 0x05
    const val TYPE_CHUNK_ACK: Byte = 0x06
    const val TYPE_NACK: Byte = 0x07
    const val TYPE_RESUME_REQUEST: Byte = 0x08

    // Messaging (0x09–0x0B)
    const val TYPE_BROADCAST: Byte = 0x09
    const val TYPE_ROUTED_MESSAGE: Byte = 0x0A
    const val TYPE_DELIVERY_ACK: Byte = 0x0B

    // ── Chunk header sizes ──────────────────────────────────────

    const val CHUNK_HEADER_SIZE_FIRST = ChunkCodec.CHUNK_HEADER_SIZE_FIRST
    const val CHUNK_HEADER_SIZE_SUBSEQUENT = ChunkCodec.CHUNK_HEADER_SIZE_SUBSEQUENT
}
