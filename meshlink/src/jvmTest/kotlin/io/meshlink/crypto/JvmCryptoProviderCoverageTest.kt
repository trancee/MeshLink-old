package io.meshlink.crypto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * JVM-specific coverage tests for [JvmCryptoProvider] branches
 * that are only reachable via JCA-backed implementations.
 */
class JvmCryptoProviderCoverageTest {

    @Test
    fun testVerifyFalseOnException() {
        val crypto = JvmCryptoProvider()

        // Test with malformed key that will cause exception
        val badPublicKey = ByteArray(32) { 0xFF.toByte() }
        val message = "test".encodeToByteArray()
        val signature = ByteArray(64)

        // verify() should catch exception and return false
        assertFalse(crypto.verify(badPublicKey, message, signature))
    }

    @Test
    fun testHkdfEdgeCases() {
        val crypto = JvmCryptoProvider()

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
    fun testX25519LowOrderPoint() {
        val crypto = JvmCryptoProvider()

        val keyPair = crypto.generateX25519KeyPair()

        // Test with all-zero public key (low-order point)
        val zeroPoint = ByteArray(32)

        // JCA throws InvalidKeyException; JvmCryptoProvider converts to IllegalArgumentException
        assertFailsWith<Exception> {
            crypto.x25519SharedSecret(keyPair.privateKey, zeroPoint)
        }
    }
}
