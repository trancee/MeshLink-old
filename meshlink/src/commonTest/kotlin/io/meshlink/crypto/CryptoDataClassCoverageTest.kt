package io.meshlink.crypto

import io.meshlink.model.KeyChangeEvent
import io.meshlink.util.constantTimeEquals
import kotlin.test.*

/**
 * Comprehensive equals() coverage tests for crypto data classes.
 * Tests all branches: equals(null), equals(different type), equals(same reference),
 * equals(different field values), equals(same field values), hashCode consistency.
 */
class CryptoDataClassCoverageTest {

    @Test fun testCryptoKeyPairEquals() {
        val publicKey1 = ByteArray(32) { 1 }
        val privateKey1 = ByteArray(32) { 2 }
        val publicKey2 = ByteArray(32) { 3 }
        val privateKey2 = ByteArray(32) { 4 }

        val a = CryptoKeyPair(publicKey1, privateKey1)
        val b = CryptoKeyPair(publicKey1.copyOf(), privateKey1.copyOf()) // same values
        val c = CryptoKeyPair(publicKey2, privateKey1) // different public
        val d = CryptoKeyPair(publicKey1, privateKey2) // different private
        val e = CryptoKeyPair(publicKey2, privateKey2) // both different

        // Test equals branches
        assertTrue(a == a) // same reference
        assertTrue(a == b) // same values
        assertFalse(a == c) // different public key
        assertFalse(a == d) // different private key
        assertFalse(a == e) // both different
        assertFalse(a.equals(null)) // null
        assertFalse(a.equals("string")) // different type

        // Test hashCode consistency
        assertEquals(a.hashCode(), b.hashCode())
        // Note: different instances might have same hash due to collision, so we don't test !=
    }

    @Test fun testTrustStoreSnapshotEquals() {
        val pins1 = mapOf(
            "peer1" to ByteArray(32) { 1 },
            "peer2" to ByteArray(32) { 2 }
        )
        val pins2 = mapOf(
            "peer1" to ByteArray(32) { 1 }, // same as pins1
            "peer2" to ByteArray(32) { 2 }
        )
        val pins3 = mapOf(
            "peer1" to ByteArray(32) { 3 }, // different key
            "peer2" to ByteArray(32) { 2 }
        )
        val pins4 = mapOf("peer3" to ByteArray(32) { 5 }) // different peers

        val a = TrustStore.Snapshot(TrustMode.STRICT, pins1)
        val b = TrustStore.Snapshot(TrustMode.STRICT, pins2) // same mode and pins
        val c = TrustStore.Snapshot(TrustMode.SOFT_REPIN, pins1) // different mode
        val d = TrustStore.Snapshot(TrustMode.STRICT, pins3) // different pins
        val e = TrustStore.Snapshot(TrustMode.STRICT, pins4) // different size

        // Test equals branches
        assertTrue(a == a) // same reference
        assertTrue(a == b) // same mode and pins
        assertFalse(a == c) // different mode
        assertFalse(a == d) // different pin values
        assertFalse(a == e) // different pins size
        assertFalse(a.equals(null)) // null
        assertFalse(a.equals("string")) // different type

        // Test hashCode consistency
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test fun testSignedPayloadEquals() {
        val signature1 = ByteArray(64) { 1 }
        val signerKey1 = ByteArray(32) { 2 }
        val signature2 = ByteArray(64) { 3 }
        val signerKey2 = ByteArray(32) { 4 }

        val a = SignedPayload(signature1, signerKey1)
        val b = SignedPayload(signature1.copyOf(), signerKey1.copyOf()) // same values
        val c = SignedPayload(signature2, signerKey1) // different signature
        val d = SignedPayload(signature1, signerKey2) // different signer key
        val e = SignedPayload(signature2, signerKey2) // both different

        // Test equals branches
        assertTrue(a == a) // same reference
        assertTrue(a == b) // same values
        assertFalse(a == c) // different signature
        assertFalse(a == d) // different signer key
        assertFalse(a == e) // both different
        assertFalse(a.equals(null)) // null
        assertFalse(a.equals("string")) // different type

        // Test hashCode consistency
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test fun testKeyRegistrationResultChangedEquals() {
        val key1 = ByteArray(32) { 1 }
        val key2 = ByteArray(32) { 2 }

        val a = KeyRegistrationResult.Changed(key1)
        val b = KeyRegistrationResult.Changed(key1.copyOf()) // same key
        val c = KeyRegistrationResult.Changed(key2) // different key

        // Test equals branches
        assertTrue(a == a) // same reference
        assertTrue(a == b) // same key values
        assertFalse(a == c) // different key
        assertFalse(a.equals(null)) // null
        assertFalse(a.equals("string")) // different type

        // Test hashCode consistency
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test fun testUnsealResultDecryptedEquals() {
        val plaintext1 = ByteArray(16) { 1 }
        val plaintext2 = ByteArray(16) { 2 }

        val a = UnsealResult.Decrypted(plaintext1)
        val b = UnsealResult.Decrypted(plaintext1.copyOf()) // same plaintext
        val c = UnsealResult.Decrypted(plaintext2) // different plaintext

        // Test equals branches
        assertTrue(a == a) // same reference
        assertTrue(a == b) // same plaintext
        assertFalse(a == c) // different plaintext
        assertFalse(a.equals(null)) // null
        assertFalse(a.equals("string")) // different type

        // Test hashCode consistency
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test fun testSealResultSealedEquals() {
        val ciphertext1 = ByteArray(32) { 1 }
        val ciphertext2 = ByteArray(32) { 2 }

        val a = SealResult.Sealed(ciphertext1)
        val b = SealResult.Sealed(ciphertext1.copyOf()) // same ciphertext
        val c = SealResult.Sealed(ciphertext2) // different ciphertext

        // Test equals branches
        assertTrue(a == a) // same reference
        assertTrue(a == b) // same ciphertext
        assertFalse(a == c) // different ciphertext
        assertFalse(a.equals(null)) // null
        assertFalse(a.equals("string")) // different type

        // Test hashCode consistency
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test fun testSecurityEngineIdentityRotationEquals() {
        val oldX25519_1 = ByteArray(32) { 1 }
        val newX25519_1 = ByteArray(32) { 2 }
        val oldEd25519_1 = ByteArray(32) { 3 }
        val newEd25519_1 = ByteArray(32) { 4 }
        val oldEd25519Priv_1 = ByteArray(32) { 5 }

        val oldX25519_2 = ByteArray(32) { 6 }
        val newX25519_2 = ByteArray(32) { 7 }
        val oldEd25519_2 = ByteArray(32) { 8 }
        val newEd25519_2 = ByteArray(32) { 9 }
        val oldEd25519Priv_2 = ByteArray(32) { 10 }

        val a = SecurityEngine.IdentityRotation(oldX25519_1, newX25519_1, oldEd25519_1, newEd25519_1, oldEd25519Priv_1)
        val b = SecurityEngine.IdentityRotation(
            oldX25519_1.copyOf(),
            newX25519_1.copyOf(),
            oldEd25519_1.copyOf(),
            newEd25519_1.copyOf(),
            oldEd25519Priv_1.copyOf()
        ) // same values
        val c = SecurityEngine.IdentityRotation(oldX25519_2, newX25519_1, oldEd25519_1, newEd25519_1, oldEd25519Priv_1) // different oldX25519
        val d = SecurityEngine.IdentityRotation(oldX25519_1, newX25519_2, oldEd25519_1, newEd25519_1, oldEd25519Priv_1) // different newX25519
        val e = SecurityEngine.IdentityRotation(oldX25519_1, newX25519_1, oldEd25519_2, newEd25519_1, oldEd25519Priv_1) // different oldEd25519
        val f = SecurityEngine.IdentityRotation(oldX25519_1, newX25519_1, oldEd25519_1, newEd25519_2, oldEd25519Priv_1) // different newEd25519
        val g = SecurityEngine.IdentityRotation(oldX25519_1, newX25519_1, oldEd25519_1, newEd25519_1, oldEd25519Priv_2) // different oldEd25519Priv

        // Test equals branches
        assertTrue(a == a) // same reference
        assertTrue(a == b) // same values
        assertFalse(a == c) // different oldX25519PublicKey
        assertFalse(a == d) // different newX25519PublicKey
        assertFalse(a == e) // different oldEd25519PublicKey
        assertFalse(a == f) // different newEd25519PublicKey
        assertFalse(a == g) // different oldEd25519PrivateKey
        assertFalse(a.equals(null)) // null
        assertFalse(a.equals("string")) // different type

        // Test hashCode consistency
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test fun testVerifyResultKeyChangedEquals() {
        val previousKey1 = ByteArray(32) { 1 }
        val previousKey2 = ByteArray(32) { 2 }

        val a = VerifyResult.KeyChanged(previousKey1)
        val b = VerifyResult.KeyChanged(previousKey1.copyOf()) // same key
        val c = VerifyResult.KeyChanged(previousKey2) // different key

        // Test equals branches
        assertTrue(a == a) // same reference
        assertTrue(a == b) // same key values
        assertFalse(a == c) // different key
        assertFalse(a.equals(null)) // null
        assertFalse(a.equals("string")) // different type

        // Test different sealed variants (coverage for sealed interface equals)
        val firstSeen = VerifyResult.FirstSeen
        val trusted = VerifyResult.Trusted
        assertFalse(a.equals(firstSeen))
        assertFalse(a.equals(trusted))

        // Test hashCode consistency
        assertEquals(a.hashCode(), b.hashCode())
    }
}