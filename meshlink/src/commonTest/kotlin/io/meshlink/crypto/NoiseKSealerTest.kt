package io.meshlink.crypto

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NoiseKSealerTest {

    private val crypto = CryptoProvider()
    private val sealer = NoiseKSealer(crypto)

    // ── Round-trip: seal/unseal with sender authentication ──

    @Test
    fun sealUnsealRoundTrip() {
        val sender = crypto.generateX25519KeyPair()
        val recipient = crypto.generateX25519KeyPair()
        val plaintext = "secret message for mesh peer".encodeToByteArray()

        val sealed = sealer.seal(recipient.publicKey, sender.privateKey, plaintext)
        val decrypted = sealer.unseal(recipient.privateKey, sender.publicKey, sealed)

        assertTrue(plaintext.contentEquals(decrypted), "Decrypted should match original")
    }

    // ── Wrong recipient key fails ──

    @Test
    fun unsealWithWrongRecipientKeyFails() {
        val sender = crypto.generateX25519KeyPair()
        val recipient = crypto.generateX25519KeyPair()
        val wrongKey = crypto.generateX25519KeyPair()
        val plaintext = "secret".encodeToByteArray()

        val sealed = sealer.seal(recipient.publicKey, sender.privateKey, plaintext)

        assertFailsWith<Exception> {
            sealer.unseal(wrongKey.privateKey, sender.publicKey, sealed)
        }
    }

    // ── Wrong sender key fails (sender authentication) ──

    @Test
    fun unsealWithWrongSenderKeyFails() {
        val sender = crypto.generateX25519KeyPair()
        val recipient = crypto.generateX25519KeyPair()
        val impersonator = crypto.generateX25519KeyPair()
        val plaintext = "authenticated message".encodeToByteArray()

        val sealed = sealer.seal(recipient.publicKey, sender.privateKey, plaintext)

        // Decrypting with wrong sender key fails — DH(s,rs) mismatch
        assertFailsWith<Exception> {
            sealer.unseal(recipient.privateKey, impersonator.publicKey, sealed)
        }
    }

    // ── Tampered sealed data fails ──

    @Test
    fun unsealTamperedDataFails() {
        val sender = crypto.generateX25519KeyPair()
        val recipient = crypto.generateX25519KeyPair()
        val plaintext = "secret".encodeToByteArray()

        val sealed = sealer.seal(recipient.publicKey, sender.privateKey, plaintext)
        val tampered = sealed.copyOf()
        tampered[40] = (tampered[40].toInt() xor 0xFF).toByte()

        assertFailsWith<Exception> {
            sealer.unseal(recipient.privateKey, sender.publicKey, tampered)
        }
    }

    // ── Each seal produces different ciphertext (forward secrecy) ──

    @Test
    fun eachSealProducesDifferentCiphertext() {
        val sender = crypto.generateX25519KeyPair()
        val recipient = crypto.generateX25519KeyPair()
        val plaintext = "same message".encodeToByteArray()

        val sealed1 = sealer.seal(recipient.publicKey, sender.privateKey, plaintext)
        val sealed2 = sealer.seal(recipient.publicKey, sender.privateKey, plaintext)

        // Different ephemeral keys → different ciphertext
        assertFalse(
            sealed1.contentEquals(sealed2),
            "Same plaintext sealed twice should produce different ciphertext"
        )

        // But both should unseal to the same plaintext
        val d1 = sealer.unseal(recipient.privateKey, sender.publicKey, sealed1)
        val d2 = sealer.unseal(recipient.privateKey, sender.publicKey, sealed2)
        assertTrue(d1.contentEquals(d2))
    }

    // ── Sealed data too short rejected ──

    @Test
    fun unsealRejectsTooShortData() {
        val recipient = crypto.generateX25519KeyPair()
        val sender = crypto.generateX25519KeyPair()

        assertFailsWith<IllegalArgumentException> {
            sealer.unseal(recipient.privateKey, sender.publicKey, ByteArray(47))
        }
    }

    // ── Session secret provides additional forward secrecy ──

    @Test
    fun sealWithSessionSecretUnsealWithSameSecretSucceeds() {
        val sender = crypto.generateX25519KeyPair()
        val recipient = crypto.generateX25519KeyPair()
        val sessionSecret = crypto.sha256("shared-session-key".encodeToByteArray())
        val plaintext = "forward-secret message".encodeToByteArray()

        val sealed = sealer.seal(recipient.publicKey, sender.privateKey, plaintext, sessionSecret)
        val decrypted = sealer.unseal(recipient.privateKey, sender.publicKey, sealed, sessionSecret)

        assertTrue(plaintext.contentEquals(decrypted))
    }

    @Test
    fun sealWithSessionSecretUnsealWithoutSecretFails() {
        val sender = crypto.generateX25519KeyPair()
        val recipient = crypto.generateX25519KeyPair()
        val sessionSecret = crypto.sha256("shared-session-key".encodeToByteArray())
        val plaintext = "forward-secret message".encodeToByteArray()

        val sealed = sealer.seal(recipient.publicKey, sender.privateKey, plaintext, sessionSecret)

        // Without session secret, decryption fails — even with correct static keys
        assertFailsWith<Exception> {
            sealer.unseal(recipient.privateKey, sender.publicKey, sealed)
        }
    }

    @Test
    fun sealWithoutSessionSecretUnsealWithSecretFails() {
        val sender = crypto.generateX25519KeyPair()
        val recipient = crypto.generateX25519KeyPair()
        val sessionSecret = crypto.sha256("shared-session-key".encodeToByteArray())
        val plaintext = "plain noise-k message".encodeToByteArray()

        val sealed = sealer.seal(recipient.publicKey, sender.privateKey, plaintext)

        // Trying to unseal with a session secret that wasn't used during seal
        assertFailsWith<Exception> {
            sealer.unseal(recipient.privateKey, sender.publicKey, sealed, sessionSecret)
        }
    }

    @Test
    fun sealWithWrongSessionSecretFails() {
        val sender = crypto.generateX25519KeyPair()
        val recipient = crypto.generateX25519KeyPair()
        val secret1 = crypto.sha256("session-1".encodeToByteArray())
        val secret2 = crypto.sha256("session-2".encodeToByteArray())
        val plaintext = "test".encodeToByteArray()

        val sealed = sealer.seal(recipient.publicKey, sender.privateKey, plaintext, secret1)

        assertFailsWith<Exception> {
            sealer.unseal(recipient.privateKey, sender.publicKey, sealed, secret2)
        }
    }

    // ── Sender authentication without session secret ──

    @Test
    fun senderAuthWorksWithoutSessionSecret() {
        val sender = crypto.generateX25519KeyPair()
        val recipient = crypto.generateX25519KeyPair()
        val plaintext = "no session, still authenticated".encodeToByteArray()

        // Seal without session secret — sender auth comes from DH(s,rs)
        val sealed = sealer.seal(recipient.publicKey, sender.privateKey, plaintext)
        val decrypted = sealer.unseal(recipient.privateKey, sender.publicKey, sealed)
        assertTrue(plaintext.contentEquals(decrypted))

        // Impersonator cannot forge without sender's private key
        val impersonator = crypto.generateX25519KeyPair()
        val forged = sealer.seal(recipient.publicKey, impersonator.privateKey, plaintext)
        assertFailsWith<Exception> {
            sealer.unseal(recipient.privateKey, sender.publicKey, forged)
        }
    }
}
