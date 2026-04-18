package io.meshlink.crypto

import io.meshlink.util.zeroize
import io.meshlink.wire.WireConstants

/**
 * Noise K E2E sealer for per-message encryption.
 *
 * Implements the standard Noise K pattern with two DH operations:
 *   DH(e, rs) — ephemeral sender × static recipient (forward secrecy)
 *   DH(s, rs) — static sender × static recipient (sender authentication)
 *
 * The combined shared secrets are mixed via HKDF to derive a per-message
 * encryption key. An optional session secret (from Noise XX handshake)
 * provides additional forward secrecy when available.
 *
 * Sealed layout: [32B ephemeral_pub | encrypted_payload_with_tag]
 */
class NoiseKSealer(private val crypto: CryptoProvider) {

    /**
     * Seal a message to a recipient's static public key, authenticated by
     * the sender's static private key.
     * Returns sealed bytes: [ephemeral_pub(32) | ciphertext+tag].
     *
     * @param senderStaticPriv Sender's static X25519 private key for DH(s, rs).
     * @param sessionSecret Optional session key from Noise XX handshake.
     *   When present, mixed into key derivation for additional forward secrecy.
     */
    fun seal(
        recipientStaticPub: ByteArray,
        senderStaticPriv: ByteArray,
        plaintext: ByteArray,
        sessionSecret: ByteArray? = null,
    ): ByteArray {
        val ephemeral = crypto.generateX25519KeyPair()
        var es: ByteArray? = null
        var ss: ByteArray? = null
        var ikm: ByteArray? = null
        var key: ByteArray? = null
        var derived: ByteArray? = null
        try {
            es = crypto.x25519SharedSecret(ephemeral.privateKey, recipientStaticPub)
            ss = crypto.x25519SharedSecret(senderStaticPriv, recipientStaticPub)
            zeroize(ephemeral.privateKey)
            ikm = es + ss + (sessionSecret ?: byteArrayOf())
            derived = crypto.hkdfSha256(ikm, byteArrayOf(), "NoiseK-seal".encodeToByteArray(), 44)
            key = derived.copyOfRange(0, 32)
            val nonce = derived.copyOfRange(32, 44)
            val ciphertext = crypto.aeadEncrypt(key, nonce, plaintext, ephemeral.publicKey)
            return ephemeral.publicKey + ciphertext
        } finally {
            zeroize(ephemeral.privateKey)
            es?.let { zeroize(it) }
            ss?.let { zeroize(it) }
            ikm?.let { zeroize(it) }
            derived?.let { zeroize(it) }
            key?.let { zeroize(it) }
        }
    }

    /**
     * Unseal a message using the recipient's static private key, verifying
     * it was sealed by the expected sender.
     * Returns the plaintext.
     *
     * @param senderStaticPub Sender's static X25519 public key for DH(s, rs).
     * @param sessionSecret Optional session key from Noise XX handshake.
     *   Must match what the sender used during [seal].
     * @throws Exception if authentication fails (tampered, wrong key, or wrong sender).
     */
    fun unseal(
        recipientStaticPriv: ByteArray,
        senderStaticPub: ByteArray,
        sealed: ByteArray,
        sessionSecret: ByteArray? = null,
    ): ByteArray {
        require(sealed.size >= WireConstants.MIN_SEALED_SIZE) {
            "Sealed data too short: ${sealed.size}"
        }
        val ephemeralPub = sealed.copyOfRange(0, 32)
        val ciphertext = sealed.copyOfRange(32, sealed.size)
        var es: ByteArray? = null
        var ss: ByteArray? = null
        var ikm: ByteArray? = null
        var key: ByteArray? = null
        var derived: ByteArray? = null
        try {
            es = crypto.x25519SharedSecret(recipientStaticPriv, ephemeralPub)
            ss = crypto.x25519SharedSecret(recipientStaticPriv, senderStaticPub)
            ikm = es + ss + (sessionSecret ?: byteArrayOf())
            derived = crypto.hkdfSha256(ikm, byteArrayOf(), "NoiseK-seal".encodeToByteArray(), 44)
            key = derived.copyOfRange(0, 32)
            val nonce = derived.copyOfRange(32, 44)
            return crypto.aeadDecrypt(key, nonce, ciphertext, ephemeralPub)
        } finally {
            es?.let { zeroize(it) }
            ss?.let { zeroize(it) }
            ikm?.let { zeroize(it) }
            derived?.let { zeroize(it) }
            key?.let { zeroize(it) }
        }
    }
}
