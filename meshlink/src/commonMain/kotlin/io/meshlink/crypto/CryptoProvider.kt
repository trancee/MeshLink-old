package io.meshlink.crypto

import io.meshlink.util.constantTimeEquals

/**
 * An Ed25519 or X25519 key pair containing the raw public and private key bytes.
 *
 * Key sizes: 32-byte public key, 32-byte private key (Ed25519 seed) or
 * 64-byte expanded private key depending on the algorithm.
 */
data class CryptoKeyPair(val publicKey: ByteArray, val privateKey: ByteArray) {
    // Constant-time: prevents timing side-channel leaks about key material.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CryptoKeyPair) return false
        return constantTimeEquals(publicKey, other.publicKey) &&
            constantTimeEquals(privateKey, other.privateKey)
    }

    override fun hashCode(): Int {
        var result = publicKey.contentHashCode()
        result = 31 * result + privateKey.contentHashCode()
        return result
    }
}

/**
 * Platform-agnostic cryptographic operations required by MeshLink.
 *
 * Provides Ed25519 signing/verification, X25519 key agreement,
 * ChaCha20-Poly1305 AEAD, SHA-256 hashing, and HKDF-SHA256 key derivation.
 *
 * Each platform provides an `actual` factory function that returns the
 * optimal implementation (e.g., CryptoKit on Apple, JCA on JVM/Android).
 */
interface CryptoProvider {
    /** Generate a new Ed25519 signing key pair. */
    fun generateEd25519KeyPair(): CryptoKeyPair

    /** Sign [data] with the Ed25519 [privateKey]. Returns a 64-byte signature. */
    fun sign(privateKey: ByteArray, data: ByteArray): ByteArray

    /** Verify an Ed25519 [signature] over [data] using [publicKey]. */
    fun verify(publicKey: ByteArray, data: ByteArray, signature: ByteArray): Boolean

    /** Generate a new X25519 key-agreement key pair. */
    fun generateX25519KeyPair(): CryptoKeyPair

    /** Compute a 32-byte X25519 shared secret from a private and public key. */
    fun x25519SharedSecret(privateKey: ByteArray, publicKey: ByteArray): ByteArray

    /** Encrypt [plaintext] with ChaCha20-Poly1305 AEAD. Returns ciphertext + 16-byte tag. */
    fun aeadEncrypt(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray = byteArrayOf()): ByteArray

    /** Decrypt ChaCha20-Poly1305 [ciphertext]. Throws on authentication failure. */
    fun aeadDecrypt(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray, aad: ByteArray = byteArrayOf()): ByteArray

    /** Compute the SHA-256 hash of [data]. Returns a 32-byte digest. */
    fun sha256(data: ByteArray): ByteArray

    /** Derive a key of [length] bytes using HKDF-SHA256. */
    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray
}

/** Platform factory for the optimal [CryptoProvider] implementation. */
expect fun CryptoProvider(): CryptoProvider
