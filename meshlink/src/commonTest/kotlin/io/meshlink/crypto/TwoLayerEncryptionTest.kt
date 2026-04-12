package io.meshlink.crypto

import io.meshlink.util.ByteArrayKey
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Boundary tests for the two-layer encryption architecture.
 *
 * Verifies the core security promise: Noise K (E2E) ensures only the
 * recipient can read the plaintext, while Noise XX (hop-by-hop) secures
 * each transport link. A relay in between sees only opaque ciphertext.
 */
class TwoLayerEncryptionTest {

    private fun key(s: String) = ByteArrayKey(s.encodeToByteArray())

    private fun createEngine(): SecurityEngine {
        val crypto = CryptoProvider()
        return SecurityEngine(crypto)
    }

    @Test
    fun senderSealedPayloadIsDecryptableOnlyByRecipient() {
        val sender = createEngine()
        val recipient = createEngine()
        val relay = createEngine()

        // Exchange keys: sender knows recipient's key, recipient knows sender's key
        sender.registerPeerKey(key("recipient"), recipient.localPublicKey)
        recipient.registerPeerKey(key("sender"), sender.localPublicKey)
        // Relay knows both keys (it's a neighbor to both)
        relay.registerPeerKey(key("sender"), sender.localPublicKey)
        relay.registerPeerKey(key("recipient"), recipient.localPublicKey)

        val plaintext = "secret mesh message".encodeToByteArray()

        // Sender seals with Noise K for the recipient
        val sealResult = sender.seal(key("recipient"), plaintext)
        assertIs<SealResult.Sealed>(sealResult)
        val ciphertext = sealResult.ciphertext

        // Recipient can unseal
        val recipientResult = recipient.unseal(ciphertext, key("sender"))
        assertIs<UnsealResult.Decrypted>(recipientResult)
        assertContentEquals(plaintext, recipientResult.plaintext)

        // Relay CANNOT unseal — it gets Failed (wrong key)
        val relayResult = relay.unseal(ciphertext, key("sender"))
        assertIs<UnsealResult.Failed>(relayResult)
    }

    @Test
    fun transportCipherProvidesBidirectionalHopEncryption() {
        val crypto = CryptoProvider()

        // Simulate Noise XX handshake output: two directional keys
        val keyAtoB = ByteArray(32) { (it + 1).toByte() }
        val keyBtoA = ByteArray(32) { (it + 33).toByte() }

        val cipherA = TransportCipher(crypto, sendKey = keyAtoB.copyOf(), receiveKey = keyBtoA.copyOf())
        val cipherB = TransportCipher(crypto, sendKey = keyBtoA.copyOf(), receiveKey = keyAtoB.copyOf())

        val message = "hop-by-hop data".encodeToByteArray()

        // A encrypts → B decrypts
        val encrypted = cipherA.encrypt(message)
        assertFalse(encrypted.contentEquals(message), "Encrypted should differ from plaintext")

        val decrypted = cipherB.decrypt(encrypted)
        assertNotNull(decrypted)
        assertContentEquals(message, decrypted)
    }

    @Test
    fun transportCipherRejectsReplayedFrame() {
        val crypto = CryptoProvider()
        val sendKey = ByteArray(32) { 0x42 }
        val recvKey = ByteArray(32) { 0x43 }

        val sender = TransportCipher(crypto, sendKey = sendKey.copyOf(), receiveKey = recvKey.copyOf())
        val receiver = TransportCipher(crypto, sendKey = recvKey.copyOf(), receiveKey = sendKey.copyOf())

        val message = "unique frame".encodeToByteArray()
        val encrypted = sender.encrypt(message)

        // First decrypt succeeds
        val first = receiver.decrypt(encrypted)
        assertNotNull(first)

        // Replayed frame fails — receiver's nonce counter has advanced,
        // so the ciphertext decrypts with the wrong nonce → AEAD tag failure
        val replayed = try {
            receiver.decrypt(encrypted)
            false // should not reach here
        } catch (_: Exception) {
            true // AEAD tag mismatch as expected
        }
        assertTrue(replayed, "Replayed frame should fail decryption")
    }

    @Test
    fun noiseKEphemeralKeyProvidesSenderForwardSecrecy() {
        val sender = createEngine()
        val recipient = createEngine()

        sender.registerPeerKey(key("recipient"), recipient.localPublicKey)
        recipient.registerPeerKey(key("sender"), sender.localPublicKey)

        val payload = "forward secret".encodeToByteArray()

        // Seal twice — should produce different ciphertext (ephemeral key per message)
        val sealed1 = (sender.seal(key("recipient"), payload) as SealResult.Sealed).ciphertext
        val sealed2 = (sender.seal(key("recipient"), payload) as SealResult.Sealed).ciphertext

        assertFalse(
            sealed1.contentEquals(sealed2),
            "Two seals of same plaintext must produce different ciphertext (ephemeral keys)",
        )

        // Both should decrypt to the same plaintext
        val plain1 = (recipient.unseal(sealed1, key("sender")) as UnsealResult.Decrypted).plaintext
        val plain2 = (recipient.unseal(sealed2, key("sender")) as UnsealResult.Decrypted).plaintext
        assertContentEquals(payload, plain1)
        assertContentEquals(payload, plain2)
    }
}
