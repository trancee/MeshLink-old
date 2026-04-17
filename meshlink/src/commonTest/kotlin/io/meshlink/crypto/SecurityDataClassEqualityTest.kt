package io.meshlink.crypto

import io.meshlink.model.KeyChangeEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * Verifies that security-sensitive data classes use constant-time equality
 * on cryptographic fields (keys, ciphertexts, signatures, plaintext).
 *
 * These tests don't prove timing properties (that requires benchmarking),
 * but they verify the equals/hashCode contracts work correctly — ensuring
 * the constant-time implementations weren't wired incorrectly.
 */
class SecurityDataClassEqualityTest {

    private val key32a = ByteArray(32) { it.toByte() }
    private val key32b = ByteArray(32) { it.toByte() }
    private val key32c = ByteArray(32) { (it + 1).toByte() }
    private val key64a = ByteArray(64) { it.toByte() }
    private val key64b = ByteArray(64) { it.toByte() }
    private val key64c = ByteArray(64) { (it + 1).toByte() }

    // ── CryptoKeyPair ───────────────────────────────────────────

    @Test
    fun cryptoKeyPairEqualWhenContentMatches() {
        val a = CryptoKeyPair(key32a, key64a)
        val b = CryptoKeyPair(key32b, key64b)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun cryptoKeyPairNotEqualWhenPublicKeyDiffers() {
        val a = CryptoKeyPair(key32a, key64a)
        val b = CryptoKeyPair(key32c, key64b)
        assertNotEquals(a, b)
    }

    @Test
    fun cryptoKeyPairNotEqualWhenPrivateKeyDiffers() {
        val a = CryptoKeyPair(key32a, key64a)
        val b = CryptoKeyPair(key32b, key64c)
        assertNotEquals(a, b)
    }

    // ── SealResult.Sealed ───────────────────────────────────────

    @Test
    fun sealedEqualWhenCiphertextMatches() {
        val a = SealResult.Sealed(key32a)
        val b = SealResult.Sealed(key32b)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun sealedNotEqualWhenCiphertextDiffers() {
        assertNotEquals(SealResult.Sealed(key32a), SealResult.Sealed(key32c))
    }

    // ── UnsealResult.Decrypted ──────────────────────────────────

    @Test
    fun decryptedEqualWhenPlaintextMatches() {
        val a = UnsealResult.Decrypted(key32a)
        val b = UnsealResult.Decrypted(key32b)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun decryptedNotEqualWhenPlaintextDiffers() {
        assertNotEquals(UnsealResult.Decrypted(key32a), UnsealResult.Decrypted(key32c))
    }

    // ── UnsealResult.Failed / TooShort (non-secret, contentEquals) ──

    @Test
    fun failedEqualWhenPayloadMatches() {
        assertEquals(UnsealResult.Failed(key32a), UnsealResult.Failed(key32b))
    }

    @Test
    fun tooShortEqualWhenPayloadMatches() {
        assertEquals(UnsealResult.TooShort(key32a), UnsealResult.TooShort(key32b))
    }

    // ── SignedPayload ───────────────────────────────────────────

    @Test
    fun signedPayloadEqualWhenBothFieldsMatch() {
        val a = SignedPayload(key64a, key32a)
        val b = SignedPayload(key64b, key32b)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun signedPayloadNotEqualWhenSignatureDiffers() {
        assertNotEquals(SignedPayload(key64a, key32a), SignedPayload(key64c, key32b))
    }

    @Test
    fun signedPayloadNotEqualWhenKeyDiffers() {
        assertNotEquals(SignedPayload(key64a, key32a), SignedPayload(key64b, key32c))
    }

    // ── KeyRegistrationResult.Changed ───────────────────────────

    @Test
    fun keyRegistrationChangedEqualWhenKeyMatches() {
        val a = KeyRegistrationResult.Changed(key32a)
        val b = KeyRegistrationResult.Changed(key32b)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun keyRegistrationChangedNotEqualWhenKeyDiffers() {
        assertNotEquals(
            KeyRegistrationResult.Changed(key32a),
            KeyRegistrationResult.Changed(key32c)
        )
    }

    // ── KeyChangeEvent ──────────────────────────────────────────

    @Test
    fun keyChangeEventEqualWhenAllFieldsMatch() {
        val peerId = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)
        val a = KeyChangeEvent(peerId.copyOf(), key32a, key64a.copyOfRange(0, 32))
        val b = KeyChangeEvent(peerId.copyOf(), key32b, key64b.copyOfRange(0, 32))
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun keyChangeEventNotEqualWhenNewKeyDiffers() {
        val peerId = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)
        assertNotEquals(
            KeyChangeEvent(peerId.copyOf(), key32a, key32a),
            KeyChangeEvent(peerId.copyOf(), key32b, key32c)
        )
    }
}
