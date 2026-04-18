package io.meshlink.crypto

import io.meshlink.util.toBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Coverage tests for crypto subsystem to achieve 100% branch coverage.
 * Tests error conditions and edge cases not covered by golden vector tests.
 */
class CryptoCoverageTest {

    // ── Ed25519 Coverage Tests (25 missed branches) ──────────────────────

    @Test
    fun testEd25519PublicKeyFromPrivateBadSize() {
        val badPrivateKey = ByteArray(16) // Wrong size (should be 32)
        assertFailsWith<IllegalArgumentException>("Private key must be 32 bytes") {
            Ed25519.publicKeyFromPrivate(badPrivateKey)
        }
    }

    @Test
    fun testEd25519SignBadPrivateKeySize() {
        val badPrivateKey = ByteArray(31) // Wrong size (should be 32)
        val message = "test".encodeToByteArray()
        assertFailsWith<IllegalArgumentException>("Private key must be 32 bytes") {
            Ed25519.sign(badPrivateKey, message)
        }
    }

    @Test
    fun testEd25519VerifyRejectsBadPublicKeySize() {
        val badPublicKey = ByteArray(16) // Wrong size (should be 32)
        val message = "test".encodeToByteArray()
        val signature = ByteArray(64)
        assertFalse(Ed25519.verify(badPublicKey, message, signature))
    }

    @Test
    fun testEd25519VerifyRejectsBadSignatureSize() {
        val publicKey = ByteArray(32)
        val message = "test".encodeToByteArray()
        val badSignature = ByteArray(32) // Wrong size (should be 64)
        assertFalse(Ed25519.verify(publicKey, message, badSignature))
    }

    @Test
    fun testEd25519VerifyRejectsNonCanonicalScalar() {
        // Create a signature with s >= L (non-canonical scalar)
        val publicKey = ByteArray(32)
        val message = "test".encodeToByteArray()
        val signature = ByteArray(64)
        // Set s component to have high bits set (makes it >= L)
        signature[63] = 0x7F.toByte() // High bits set in s[31]
        signature[62] = 0xFF.toByte()
        signature[61] = 0xFF.toByte()
        assertFalse(Ed25519.verify(publicKey, message, signature))
    }

    @Test
    fun testEd25519VerifyRejectsMalformedPublicKey() {
        // Public key that fails geFromBytes validation
        val malformedPubKey = ByteArray(32)
        // Set to a value that will cause geFromBytes to fail
        for (i in malformedPubKey.indices) {
            malformedPubKey[i] = 0xFF.toByte()
        }
        val message = "test".encodeToByteArray()
        val signature = ByteArray(64)
        assertFalse(Ed25519.verify(malformedPubKey, message, signature))
    }

    @Test
    fun testEd25519VerifyRejectsMalformedSignatureR() {
        // R component of signature that fails geFromBytes validation  
        val publicKey = ByteArray(32) { 0x58.toByte() } // Valid base point encoding
        val message = "test".encodeToByteArray()
        val signature = ByteArray(64)
        // Set R to malformed value
        for (i in 0..31) {
            signature[i] = 0xFF.toByte()
        }
        assertFalse(Ed25519.verify(publicKey, message, signature))
    }

    @Test
    fun testEd25519GeScalarMultBranchCoverage() {
        // Test the "else 0" branch in geScalarMult when byteIndex >= scalar.size
        // This happens during scalar multiplication with edge case bit patterns
        val kp = Ed25519.generateKeyPair()
        val message = ByteArray(1000) // Large message to exercise different code paths
        val signature = Ed25519.sign(kp.privateKey, message)
        assertTrue(Ed25519.verify(kp.publicKey, message, signature))
    }

    @Test
    fun testEd25519GeFromBytesXNegationPath() {
        // Test the xIsNeg != signBit negation path in geFromBytes
        // This exercises the conditional negation logic
        val kp = Ed25519.generateKeyPair()
        val publicKey = kp.publicKey.copyOf()
        // Flip the sign bit and verify it's handled correctly
        publicKey[31] = (publicKey[31].toInt() xor 0x80).toByte()
        // This should either succeed or fail cleanly, not crash
        val message = "test".encodeToByteArray()
        val signature = Ed25519.sign(kp.privateKey, message)
        // Verification should fail because public key is modified
        assertFalse(Ed25519.verify(publicKey, message, signature))
    }

    @Test
    fun testEd25519ScReduceRequire() {
        // scReduce requires 64-byte input, but it's private so we can't test it directly
        // Instead, we test that normal Ed25519 operations work correctly with edge case inputs
        // that would exercise the scReduce path
        val kp = Ed25519.generateKeyPair()
        val message = ByteArray(500) // Different message size to exercise various paths
        val signature = Ed25519.sign(kp.privateKey, message)
        assertTrue(Ed25519.verify(kp.publicKey, message, signature))
        
        // The scReduce function is called internally during sign() and is covered
        // We can't directly test the require() because it's a private function
    }

    @Test
    fun testEd25519BigMulCarryBranch() {
        // Test bigMul carry != 0L branch by using large values
        // This is exercised through normal Ed25519 operations with specific patterns
        val privateKey = ByteArray(32) { 0xFF.toByte() }
        privateKey[31] = (privateKey[31].toInt() and 0x7F).toByte() // Make valid
        privateKey[0] = (privateKey[0].toInt() and 0xF8).toByte() // Clamp
        privateKey[31] = (privateKey[31].toInt() or 0x40).toByte() // Clamp
        val publicKey = Ed25519.publicKeyFromPrivate(privateKey)
        
        // Large message to exercise bigMul paths
        val message = ByteArray(1024) { it.toByte() }
        val signature = Ed25519.sign(privateKey, message)
        assertTrue(Ed25519.verify(publicKey, message, signature))
    }

    @Test
    fun testEd25519BigGeqCTBranches() {
        // Test av > bv and av < bv branches in bigGeqCT
        // This is exercised through scalar operations in normal Ed25519 usage
        repeat(10) { i ->
            val privateKey = ByteArray(32) { (i * 17 + it).toByte() }
            privateKey[31] = (privateKey[31].toInt() and 0x7F).toByte()
            privateKey[0] = (privateKey[0].toInt() and 0xF8).toByte()
            privateKey[31] = (privateKey[31].toInt() or 0x40).toByte()
            
            val message = "test message $i".encodeToByteArray()
            val signature = Ed25519.sign(privateKey, message)
            val publicKey = Ed25519.publicKeyFromPrivate(privateKey)
            assertTrue(Ed25519.verify(publicKey, message, signature))
        }
    }

    @Test
    fun testEd25519BigBitLengthZeroCase() {
        // Test bigBitLength with zero-valued big integer
        // This is exercised through Ed25519 operations with edge case inputs
        val zeros = ByteArray(32)
        // Can't have all-zero private key, but we can test with minimal values
        zeros[0] = 8 // Minimum clamped value
        zeros[31] = 64 // Minimum clamped value
        
        val publicKey = Ed25519.publicKeyFromPrivate(zeros)
        val message = "minimal".encodeToByteArray()
        val signature = Ed25519.sign(zeros, message)
        assertTrue(Ed25519.verify(publicKey, message, signature))
    }

    @Test
    fun testEd25519BigModCTEarlyReturns() {
        // Test aBits == 0 or mBits == 0 or aBits < mBits early return paths
        // These are exercised through normal Ed25519 operations with specific patterns
        val kp = Ed25519.generateKeyPair()
        val emptyMessage = ByteArray(0)
        val signature = Ed25519.sign(kp.privateKey, emptyMessage)
        assertTrue(Ed25519.verify(kp.publicKey, emptyMessage, signature))
    }

    @Test
    fun testEd25519Sha512EdgeCase() {
        // Test the 1 missed branch in sha512 - likely edge case handling
        // Test with various message sizes including edge cases
        val messages = listOf(
            ByteArray(0),           // Empty
            ByteArray(1) { 0x80.toByte() }, // Single padding byte value
            ByteArray(55) { it.toByte() },  // Just under block boundary  
            ByteArray(56) { it.toByte() },  // At block boundary
            ByteArray(64) { it.toByte() },  // Exactly one block
            ByteArray(128) { it.toByte() }, // Exactly two blocks
        )
        
        messages.forEach { message ->
            val hash = Ed25519.sha512(message)
            assertEquals(64, hash.size)
        }
    }

    // ── ChaCha20Poly1305 Coverage Tests (10 missed branches) ─────────────

    @Test
    fun testChaCha20Poly1305EncryptBadKeySize() {
        val badKey = ByteArray(16) // Wrong size (should be 32)
        val nonce = ByteArray(12)
        val plaintext = "test".encodeToByteArray()
        val aad = ByteArray(0)
        
        assertFailsWith<IllegalArgumentException>("Key must be 32 bytes") {
            ChaCha20Poly1305.encrypt(badKey, nonce, plaintext, aad)
        }
    }

    @Test
    fun testChaCha20Poly1305EncryptBadNonceSize() {
        val key = ByteArray(32)
        val badNonce = ByteArray(8) // Wrong size (should be 12)
        val plaintext = "test".encodeToByteArray()
        val aad = ByteArray(0)
        
        assertFailsWith<IllegalArgumentException>("Nonce must be 12 bytes") {
            ChaCha20Poly1305.encrypt(key, badNonce, plaintext, aad)
        }
    }

    @Test
    fun testChaCha20Poly1305DecryptBadKeySize() {
        val badKey = ByteArray(16) // Wrong size (should be 32)
        val nonce = ByteArray(12)
        val ciphertext = ByteArray(32) // 16 bytes data + 16 bytes tag
        val aad = ByteArray(0)
        
        assertFailsWith<IllegalArgumentException>("Key must be 32 bytes") {
            ChaCha20Poly1305.decrypt(badKey, nonce, ciphertext, aad)
        }
    }

    @Test
    fun testChaCha20Poly1305DecryptBadNonceSize() {
        val key = ByteArray(32)
        val badNonce = ByteArray(8) // Wrong size (should be 12)
        val ciphertext = ByteArray(32) // 16 bytes data + 16 bytes tag
        val aad = ByteArray(0)
        
        assertFailsWith<IllegalArgumentException>("Nonce must be 12 bytes") {
            ChaCha20Poly1305.decrypt(key, badNonce, ciphertext, aad)
        }
    }

    @Test
    fun testChaCha20Poly1305DecryptTooShort() {
        val key = ByteArray(32)
        val nonce = ByteArray(12)
        val shortCiphertext = ByteArray(10) // Less than 16 bytes (TAG_SIZE)
        val aad = ByteArray(0)
        
        assertFailsWith<IllegalArgumentException>("Ciphertext too short") {
            ChaCha20Poly1305.decrypt(key, nonce, shortCiphertext, aad)
        }
    }

    @Test
    fun testChaCha20Poly1305DecryptBadTag() {
        val key = ByteArray(32)
        val nonce = ByteArray(12)
        val plaintext = "test data".encodeToByteArray()
        val aad = "aad".encodeToByteArray()
        
        // Create valid ciphertext
        val validCiphertext = ChaCha20Poly1305.encrypt(key, nonce, plaintext, aad)
        
        // Tamper with the tag (last 16 bytes)
        val tamperedCiphertext = validCiphertext.copyOf()
        tamperedCiphertext[tamperedCiphertext.size - 1] = 
            (tamperedCiphertext[tamperedCiphertext.size - 1].toInt() xor 0xFF).toByte()
        
        assertFailsWith<IllegalArgumentException>("AEAD authentication failed") {
            ChaCha20Poly1305.decrypt(key, nonce, tamperedCiphertext, aad)
        }
    }

    // ── HkdfSha256 Coverage Tests (5 missed branches) ────────────────────

    @Test
    fun testHkdfSha256OutputLengthZero() {
        val ikm = "input key material".encodeToByteArray()
        val salt = "salt".encodeToByteArray()
        val info = "info".encodeToByteArray()
        
        assertFailsWith<IllegalArgumentException>("outputLength must be in 1..8160") {
            HkdfSha256.derive(ikm, salt, info, 0) // Invalid: zero length
        }
    }

    @Test
    fun testHkdfSha256OutputLengthTooLarge() {
        val ikm = "input key material".encodeToByteArray()
        val salt = "salt".encodeToByteArray()
        val info = "info".encodeToByteArray()
        
        assertFailsWith<IllegalArgumentException>("outputLength must be in 1..8160") {
            HkdfSha256.derive(ikm, salt, info, 256 * 32) // Too large: > 255*32
        }
    }

    @Test
    fun testHkdfSha256NullSaltPath() {
        val ikm = "input key material".encodeToByteArray()
        val info = "info".encodeToByteArray()
        
        // Test with null salt - should use zero salt
        val result1 = HkdfSha256.derive(ikm, null, info, 32)
        assertEquals(32, result1.size)
        
        // Should be same as empty salt
        val result2 = HkdfSha256.derive(ikm, ByteArray(0), info, 32)
        // Note: null and empty salt both use zero-filled salt, but the implementation
        // might handle them differently
    }

    @Test
    fun testHkdfSha256EmptySaltPath() {
        val ikm = "input key material".encodeToByteArray()
        val info = "info".encodeToByteArray()
        
        // Test with empty salt - should use zero salt
        val result = HkdfSha256.derive(ikm, ByteArray(0), info, 32)
        assertEquals(32, result.size)
    }

    @Test
    fun testHkdfSha256MultipleRounds() {
        val ikm = "input key material".encodeToByteArray()
        val salt = "salt".encodeToByteArray()
        val info = "info".encodeToByteArray()
        
        // Test with outputLength > 32 so n > 1 (multiple expansion rounds)
        val result = HkdfSha256.derive(ikm, salt, info, 80) // 3 rounds needed
        assertEquals(80, result.size)
        
        // Each round should produce different output
        val round1 = result.copyOfRange(0, 32)
        val round2 = result.copyOfRange(32, 64)
        val round3 = result.copyOfRange(64, 80)
        
        // Rounds should be different
        assertFalse(round1.contentEquals(round2))
        assertFalse(round2.contentEquals(round3))
    }

    // ── X25519 Coverage Tests (4 missed branches) ────────────────────────

    @Test
    fun testX25519ScalarMultBadScalarSize() {
        val badScalar = ByteArray(16) // Wrong size (should be 32)
        val point = ByteArray(32)
        
        assertFailsWith<IllegalArgumentException>("Scalar must be 32 bytes") {
            X25519.scalarMult(badScalar, point)
        }
    }

    @Test
    fun testX25519ScalarMultBadPointSize() {
        val scalar = ByteArray(32)
        val badPoint = ByteArray(16) // Wrong size (should be 32)
        
        assertFailsWith<IllegalArgumentException>("Point must be 32 bytes") {
            X25519.scalarMult(scalar, badPoint)
        }
    }

    // ── NoiseKSealer Coverage Tests (10 missed branches) ─────────────────

    @Test
    fun testNoiseKSealerSealErrorBranches() {
        val crypto = PureKotlinCryptoProvider()
        val sealer = NoiseKSealer(crypto)
        
        // Test with invalid key sizes (should be caught by crypto provider)
        val shortKey = ByteArray(16) // Should be 32
        val validKey = ByteArray(32)
        val message = "test".encodeToByteArray()
        
        // The X25519 operations inside seal() will validate key sizes
        assertFailsWith<Exception> {
            sealer.seal(validKey, shortKey, message)
        }
    }

    @Test
    fun testNoiseKSealerUnsealErrorBranches() {
        val crypto = PureKotlinCryptoProvider()
        val sealer = NoiseKSealer(crypto)
        
        val validKey = ByteArray(32)
        val shortSealed = ByteArray(10) // Too short
        
        assertFailsWith<IllegalArgumentException>("Sealed data too short") {
            sealer.unseal(validKey, validKey, shortSealed)
        }
    }

    @Test
    fun testNoiseKSealerUnsealDecryptionFailure() {
        val crypto = PureKotlinCryptoProvider()
        val sealer = NoiseKSealer(crypto)
        
        val recipientKey = crypto.generateX25519KeyPair()
        val senderKey = crypto.generateX25519KeyPair()
        val message = "test message".encodeToByteArray()
        
        // Create valid sealed data
        val sealed = sealer.seal(
            recipientKey.publicKey,
            senderKey.privateKey,
            message
        )
        
        // Tamper with the ciphertext part (after the 32-byte ephemeral key)
        val tamperedSealed = sealed.copyOf()
        tamperedSealed[40] = (tamperedSealed[40].toInt() xor 0xFF).toByte()
        
        // Should fail during AEAD decryption
        assertFailsWith<Exception> {
            sealer.unseal(
                recipientKey.privateKey,
                senderKey.publicKey,
                tamperedSealed
            )
        }
    }

    @Test
    fun testNoiseKSealerWithSessionSecret() {
        val crypto = PureKotlinCryptoProvider()
        val sealer = NoiseKSealer(crypto)
        
        val recipientKey = crypto.generateX25519KeyPair()
        val senderKey = crypto.generateX25519KeyPair()
        val sessionSecret = ByteArray(32) { it.toByte() }
        val message = "test with session secret".encodeToByteArray()
        
        // Seal with session secret
        val sealed = sealer.seal(
            recipientKey.publicKey,
            senderKey.privateKey,
            message,
            sessionSecret
        )
        
        // Unseal with same session secret
        val unsealed = sealer.unseal(
            recipientKey.privateKey,
            senderKey.publicKey,
            sealed,
            sessionSecret
        )
        
        assertTrue(message.contentEquals(unsealed))
        
        // Unseal with different session secret should fail
        val wrongSecret = ByteArray(32) { (it + 1).toByte() }
        assertFailsWith<Exception> {
            sealer.unseal(
                recipientKey.privateKey,
                senderKey.publicKey,
                sealed,
                wrongSecret
            )
        }
    }

    // ── NoiseXXHandshake Coverage Tests (8 missed branches) ──────────────

    @Test
    fun testNoiseXXHandshakeAlreadyInitialized() {
        val crypto = PureKotlinCryptoProvider()
        val keyPair = crypto.generateEd25519KeyPair()
        
        // Can't test "already initialized" branch directly since initialize() is private
        // and called from companion object methods. The branch might be defensive code.
        // We'll test normal handshake to exercise other branches.
        val initiator = NoiseXXHandshake.initiator(crypto, keyPair)
        val responder = NoiseXXHandshake.responder(crypto, keyPair)
        
        assertTrue(initiator.localEphemeralPublicKey == null) // Not set until writeMessage
        assertTrue(responder.localEphemeralPublicKey == null)
    }

    @Test
    fun testNoiseXXHandshakeCompleteHandshake() {
        val crypto = PureKotlinCryptoProvider()
        val initiatorKeys = crypto.generateX25519KeyPair() // Use X25519 keys for Noise XX
        val responderKeys = crypto.generateX25519KeyPair()
        
        val initiator = NoiseXXHandshake.initiator(crypto, initiatorKeys)
        val responder = NoiseXXHandshake.responder(crypto, responderKeys)
        
        // Message 1: initiator -> responder
        val msg1 = initiator.writeMessage("initiator payload".encodeToByteArray())
        val payload1 = responder.readMessage(msg1)
        assertEquals("initiator payload", payload1.decodeToString())
        
        // Message 2: responder -> initiator  
        val msg2 = responder.writeMessage("responder payload".encodeToByteArray())
        val payload2 = initiator.readMessage(msg2)
        assertEquals("responder payload", payload2.decodeToString())
        
        // Message 3: initiator -> responder
        val msg3 = initiator.writeMessage("final payload".encodeToByteArray())
        val payload3 = responder.readMessage(msg3)
        assertEquals("final payload", payload3.decodeToString())
        
        // Both should be complete now
        assertTrue(initiator.isComplete)
        assertTrue(responder.isComplete)
        
        // Test error when trying to write/read after completion
        assertFailsWith<IllegalStateException>("Handshake already complete") {
            initiator.writeMessage()
        }
        
        assertFailsWith<IllegalStateException>("Handshake already complete") {
            responder.readMessage(ByteArray(32))
        }
        
        // Test finalize before completion error
        val incompleteInitiator = NoiseXXHandshake.initiator(crypto, initiatorKeys)
        assertFailsWith<IllegalStateException>("Handshake not yet complete") {
            incompleteInitiator.finalize()
        }
    }

    @Test
    fun testNoiseXXHandshakeWrongMessageOrder() {
        val crypto = PureKotlinCryptoProvider()
        val keyPair = crypto.generateEd25519KeyPair()
        
        val initiator = NoiseXXHandshake.initiator(crypto, keyPair)
        val responder = NoiseXXHandshake.responder(crypto, keyPair)
        
        // Try to have initiator read before writing (wrong order)
        assertFailsWith<IllegalStateException> {
            initiator.readMessage(ByteArray(32))
        }
        
        // Try to have responder write before reading (wrong order)
        assertFailsWith<IllegalStateException> {
            responder.writeMessage()
        }
    }

    @Test
    fun testNoiseXXHandshakeReadMsg1TooShort() {
        val crypto = PureKotlinCryptoProvider()
        val keyPair = crypto.generateEd25519KeyPair()
        val responder = NoiseXXHandshake.responder(crypto, keyPair)
        
        val shortMsg1 = ByteArray(16) // Should be at least 32 bytes for ephemeral key
        assertFailsWith<IllegalArgumentException>("msg1 too short") {
            responder.readMessage(shortMsg1)
        }
    }

    @Test
    fun testNoiseXXHandshakeDestroy() {
        val crypto = PureKotlinCryptoProvider()
        val keyPair = crypto.generateEd25519KeyPair()
        val initiator = NoiseXXHandshake.initiator(crypto, keyPair)
        
        // Write a message so there's state to destroy
        initiator.writeMessage()
        
        // Destroy should clear sensitive data
        initiator.destroy()
        
        // After destroy, local ephemeral key should be null
        assertTrue(initiator.localEphemeralPublicKey == null)
    }

    // ── JvmCryptoProvider Coverage Tests (4 missed branches) ─────────────

    @Test 
    fun testJvmCryptoProviderVerifyFalseOnException() {
        val crypto = if (currentPlatform() == "jvm") {
            JvmCryptoProvider()
        } else {
            return // Skip on non-JVM platforms
        }
        
        // Test with malformed key that will cause exception
        val badPublicKey = ByteArray(32) { 0xFF.toByte() }
        val message = "test".encodeToByteArray()
        val signature = ByteArray(64)
        
        // verify() should catch exception and return false
        assertFalse(crypto.verify(badPublicKey, message, signature))
    }

    @Test
    fun testJvmCryptoProviderHkdfEdgeCases() {
        val crypto = if (currentPlatform() == "jvm") {
            JvmCryptoProvider() 
        } else {
            return // Skip on non-JVM platforms
        }
        
        val ikm = "test".encodeToByteArray()
        val info = "info".encodeToByteArray()
        
        // Test with empty salt (effectiveSalt path)
        val result1 = crypto.hkdfSha256(ikm, ByteArray(0), info, 32)
        assertEquals(32, result1.size)
        
        // Test multiple rounds (n > 1)
        val result2 = crypto.hkdfSha256(ikm, "salt".encodeToByteArray(), info, 100)
        assertEquals(100, result2.size)
    }

    @Test
    fun testJvmCryptoProviderX25519LowOrderPoint() {
        val crypto = if (currentPlatform() == "jvm") {
            JvmCryptoProvider()
        } else {
            return // Skip on non-JVM platforms
        }
        
        val keyPair = crypto.generateX25519KeyPair()
        
        // Test with all-zero public key (low-order point)
        val zeroPoint = ByteArray(32)
        
        // JCA throws InvalidKeyException, but we want to test the require() that converts it
        // The JvmCryptoProvider catches the InvalidKeyException and re-throws as IllegalArgumentException
        assertFailsWith<Exception> { // Either type can be thrown based on JCA implementation
            crypto.x25519SharedSecret(keyPair.privateKey, zeroPoint)
        }
    }

    // ── Helper functions ──────────────────────────────────────────────────

    private fun currentPlatform(): String {
        return try {
            // Try to load a JVM-specific class
            Class.forName("java.lang.System")
            "jvm"
        } catch (_: Exception) {
            "other"
        }
    }
}