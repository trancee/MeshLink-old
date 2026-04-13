package io.meshlink.crypto

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TransportCipherTest {

    private val crypto = CryptoProvider()

    @Test
    fun encryptDecryptRoundTrip() {
        val sendKey = ByteArray(32) { it.toByte() }
        val receiveKey = ByteArray(32) { (it + 32).toByte() }
        val sender = TransportCipher(crypto, sendKey.copyOf(), receiveKey.copyOf())
        // Receiver uses swapped keys (sender's send = receiver's receive)
        val receiver = TransportCipher(crypto, receiveKey.copyOf(), sendKey.copyOf())

        val plaintext = "hello transport cipher".encodeToByteArray()
        val ciphertext = sender.encrypt(plaintext)

        // Ciphertext should be longer (includes 16-byte tag)
        assertEquals(plaintext.size + 16, ciphertext.size)

        val decrypted = receiver.decrypt(ciphertext)
        assertContentEquals(plaintext, decrypted)
    }

    @Test
    fun multipleMessagesUseIncrementingNonces() {
        val sendKey = ByteArray(32) { it.toByte() }
        val receiveKey = ByteArray(32) { (it + 32).toByte() }
        val sender = TransportCipher(crypto, sendKey.copyOf(), receiveKey.copyOf())
        val receiver = TransportCipher(crypto, receiveKey.copyOf(), sendKey.copyOf())

        for (i in 0 until 10) {
            val msg = "message $i".encodeToByteArray()
            val ct = sender.encrypt(msg)
            val pt = receiver.decrypt(ct)
            assertContentEquals(msg, pt, "Message $i should decrypt correctly")
        }
    }

    @Test
    fun tamperedCiphertextRejected() {
        val sendKey = ByteArray(32) { it.toByte() }
        val receiveKey = ByteArray(32) { (it + 32).toByte() }
        val sender = TransportCipher(crypto, sendKey.copyOf(), receiveKey.copyOf())
        val receiver = TransportCipher(crypto, receiveKey.copyOf(), sendKey.copyOf())

        val ct = sender.encrypt("secret".encodeToByteArray())
        val tampered = ct.copyOf()
        tampered[0] = (tampered[0].toInt() xor 0xFF).toByte()

        assertFailsWith<Exception> {
            receiver.decrypt(tampered)
        }
    }

    @Test
    fun destroyZeroizesKeys() {
        val sendKey = ByteArray(32) { 0xAA.toByte() }
        val receiveKey = ByteArray(32) { 0xBB.toByte() }
        val cipher = TransportCipher(crypto, sendKey, receiveKey)
        cipher.destroy()

        // After destroy, keys should be zeroed
        assertTrue(sendKey.all { it == 0.toByte() }, "Send key should be zeroized")
        assertTrue(receiveKey.all { it == 0.toByte() }, "Receive key should be zeroized")
    }

    @Test
    fun nonceOverflowThrowsOnEncrypt() {
        val sendKey = ByteArray(32) { it.toByte() }
        val receiveKey = ByteArray(32) { (it + 32).toByte() }
        // Start nonce at MAX_VALUE — next encrypt should throw
        val cipher = TransportCipher(
            crypto,
            sendKey.copyOf(),
            receiveKey.copyOf(),
            initialSendNonce = ULong.MAX_VALUE,
        )
        assertFailsWith<IllegalStateException>("Should throw on nonce overflow") {
            cipher.encrypt("test".encodeToByteArray())
        }
    }

    @Test
    fun nonceOverflowThrowsOnDecrypt() {
        val sendKey = ByteArray(32) { it.toByte() }
        val receiveKey = ByteArray(32) { (it + 32).toByte() }
        // Encrypt one frame normally
        val sender = TransportCipher(crypto, sendKey.copyOf(), receiveKey.copyOf())
        val ct = sender.encrypt("test".encodeToByteArray())
        // Receiver starts at MAX_VALUE — should throw
        val receiver = TransportCipher(
            crypto,
            receiveKey.copyOf(),
            sendKey.copyOf(),
            initialReceiveNonce = ULong.MAX_VALUE,
        )
        assertFailsWith<IllegalStateException>("Should throw on receive nonce overflow") {
            receiver.decrypt(ct)
        }
    }
}
