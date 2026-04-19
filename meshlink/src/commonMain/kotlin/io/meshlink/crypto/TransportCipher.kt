package io.meshlink.crypto

import io.meshlink.util.zeroize

/** Thrown when a [TransportCipher] nonce counter reaches its maximum value. */
class NonceExhaustedException(message: String) : IllegalStateException(message)

/**
 * Per-peer transport cipher for Noise XX hop-by-hop encryption.
 *
 * After a Noise XX handshake completes, both peers derive symmetric
 * [sendKey] and [receiveKey]. Every frame sent over the BLE link is
 * encrypted with ChaCha20-Poly1305 using the sending key and a monotonic
 * nonce counter, and decrypted on the other side with the receiving key.
 *
 * **Nonce format:** 4 zero bytes ‖ 8-byte little-endian counter.
 * This matches the Noise protocol nonce construction.
 *
 * **Thread safety:** Callers must ensure that `encrypt` and `decrypt` are
 * not called concurrently for the same peer. MeshLink serializes per-peer
 * operations through its coroutine scope.
 */
internal class TransportCipher(
    private val crypto: CryptoProvider,
    private val sendKey: ByteArray,
    private val receiveKey: ByteArray,
    initialSendNonce: ULong = 0uL,
    initialReceiveNonce: ULong = 0uL,
) {
    private var sendNonce: ULong = initialSendNonce
    private var receiveNonce: ULong = initialReceiveNonce

    /**
     * Encrypt a frame for sending.
     * Returns the ciphertext (frame.size + 16 bytes for the Poly1305 tag).
     */
    fun encrypt(plaintext: ByteArray): ByteArray {
        if (sendNonce >= ULong.MAX_VALUE) {
            throw NonceExhaustedException("Transport cipher send nonce exhausted — session must be rekeyed")
        }
        val nonce = nonceBytes(sendNonce++)
        return crypto.aeadEncrypt(sendKey, nonce, plaintext)
    }

    /**
     * Decrypt a received frame.
     * @throws IllegalArgumentException if authentication fails (tampered or wrong key).
     */
    fun decrypt(ciphertext: ByteArray): ByteArray {
        if (receiveNonce >= ULong.MAX_VALUE) {
            throw NonceExhaustedException("Transport cipher receive nonce exhausted — session must be rekeyed")
        }
        val nonce = nonceBytes(receiveNonce++)
        return crypto.aeadDecrypt(receiveKey, nonce, ciphertext)
    }

    /** Zeroize key material when the session is torn down. */
    fun destroy() {
        sendKey.zeroize()
        receiveKey.zeroize()
    }

    private fun nonceBytes(counter: ULong): ByteArray {
        val nonce = ByteArray(12)
        // First 4 bytes: zero (Noise convention)
        // Last 8 bytes: little-endian counter
        var c = counter
        for (i in 4..11) {
            nonce[i] = (c and 0xFFuL).toByte()
            c = c shr 8
        }
        return nonce
    }
}
