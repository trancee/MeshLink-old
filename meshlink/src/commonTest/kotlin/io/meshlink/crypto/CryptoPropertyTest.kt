package io.meshlink.crypto

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Property-based fuzz tests for cryptographic primitives.
 *
 * Each test generates randomized inputs and verifies algebraic properties
 * that must hold for all valid inputs — not just golden-vector happy paths.
 * Uses `Random(seed = 42)` for reproducibility per project convention.
 *
 * Uses the platform [CryptoProvider] (JCA on JVM) rather than
 * [PureKotlinCryptoProvider] because these tests validate *algebraic
 * properties* (sign/verify round-trip, commutativity, AEAD symmetry),
 * not a specific implementation. The [DifferentialCryptoTest] in `jvmTest`
 * cross-validates PureKotlin vs JCA.
 */
class CryptoPropertyTest {

    private val rng = Random(seed = 42)
    private val crypto: CryptoProvider = CryptoProvider()
    private val iterations = cryptoTestIterations()

    // ── Ed25519: sign/verify round-trip ─────────────────────────

    @Test
    fun ed25519SignVerifyRoundTripsForRandomPayloads() {
        repeat(iterations) {
            val keyPair = crypto.generateEd25519KeyPair()
            val message = rng.nextBytes(rng.nextInt(0, 1024))
            val signature = crypto.sign(keyPair.privateKey, message)
            assertTrue(
                crypto.verify(keyPair.publicKey, message, signature),
                "Round-trip failed at iteration $it, msgLen=${message.size}"
            )
        }
    }

    @Test
    fun ed25519VerifyRejectsWrongKey() {
        repeat(iterations) {
            val keyPair1 = crypto.generateEd25519KeyPair()
            val keyPair2 = crypto.generateEd25519KeyPair()
            val message = rng.nextBytes(rng.nextInt(1, 256))
            val signature = crypto.sign(keyPair1.privateKey, message)
            assertTrue(
                !crypto.verify(keyPair2.publicKey, message, signature),
                "Wrong-key verification should fail at iteration $it"
            )
        }
    }

    @Test
    fun ed25519VerifyRejectsTamperedMessage() {
        repeat(iterations) {
            val keyPair = crypto.generateEd25519KeyPair()
            val message = rng.nextBytes(rng.nextInt(1, 256))
            val signature = crypto.sign(keyPair.privateKey, message)
            val tampered = message.copyOf()
            val idx = rng.nextInt(tampered.size)
            tampered[idx] = (tampered[idx].toInt() xor 0xFF).toByte()
            assertTrue(
                !crypto.verify(keyPair.publicKey, tampered, signature),
                "Tampered-message verification should fail at iteration $it"
            )
        }
    }

    @Test
    fun ed25519VerifyRejectsTamperedSignature() {
        repeat(iterations) {
            val keyPair = crypto.generateEd25519KeyPair()
            val message = rng.nextBytes(rng.nextInt(1, 256))
            val signature = crypto.sign(keyPair.privateKey, message)
            val tampered = signature.copyOf()
            val idx = rng.nextInt(tampered.size)
            tampered[idx] = (tampered[idx].toInt() xor 0xFF).toByte()
            assertTrue(
                !crypto.verify(keyPair.publicKey, message, tampered),
                "Tampered-signature verification should fail at iteration $it"
            )
        }
    }

    // ── X25519: shared secret commutativity ─────────────────────

    @Test
    fun x25519SharedSecretIsCommutative() {
        repeat(iterations) {
            val alice = crypto.generateX25519KeyPair()
            val bob = crypto.generateX25519KeyPair()
            val secretAB = crypto.x25519SharedSecret(alice.privateKey, bob.publicKey)
            val secretBA = crypto.x25519SharedSecret(bob.privateKey, alice.publicKey)
            assertContentEquals(
                secretAB, secretBA,
                "Shared secret not commutative at iteration $it"
            )
        }
    }

    @Test
    fun x25519DifferentKeyPairsProduceDifferentSecrets() {
        repeat(iterations) {
            val alice = crypto.generateX25519KeyPair()
            val bob = crypto.generateX25519KeyPair()
            val carol = crypto.generateX25519KeyPair()
            val secretAB = crypto.x25519SharedSecret(alice.privateKey, bob.publicKey)
            val secretAC = crypto.x25519SharedSecret(alice.privateKey, carol.publicKey)
            assertTrue(
                !secretAB.contentEquals(secretAC),
                "Different peers should produce different secrets at iteration $it"
            )
        }
    }

    // ── ChaCha20-Poly1305: encrypt/decrypt symmetry ─────────────

    @Test
    fun aeadEncryptDecryptRoundTripsForRandomPayloads() {
        repeat(iterations) {
            val key = rng.nextBytes(32)
            val nonce = rng.nextBytes(12)
            val plaintext = rng.nextBytes(rng.nextInt(0, 2048))
            val aad = rng.nextBytes(rng.nextInt(0, 64))
            val ciphertext = crypto.aeadEncrypt(key, nonce, plaintext, aad)
            val decrypted = crypto.aeadDecrypt(key, nonce, ciphertext, aad)
            assertContentEquals(
                plaintext, decrypted,
                "AEAD round-trip failed at iteration $it, ptLen=${plaintext.size}"
            )
        }
    }

    @Test
    fun aeadCiphertextDiffersFromPlaintext() {
        repeat(iterations) {
            val key = rng.nextBytes(32)
            val nonce = rng.nextBytes(12)
            val plaintext = rng.nextBytes(rng.nextInt(16, 256))
            val ciphertext = crypto.aeadEncrypt(key, nonce, plaintext)
            assertTrue(
                !plaintext.contentEquals(ciphertext.copyOfRange(0, plaintext.size)),
                "Ciphertext prefix should differ from plaintext at iteration $it"
            )
        }
    }

    @Test
    fun aeadDecryptRejectsWrongKey() {
        repeat(iterations) {
            val key1 = rng.nextBytes(32)
            val key2 = rng.nextBytes(32)
            val nonce = rng.nextBytes(12)
            val plaintext = rng.nextBytes(rng.nextInt(1, 256))
            val ciphertext = crypto.aeadEncrypt(key1, nonce, plaintext)
            val failed = runCatching { crypto.aeadDecrypt(key2, nonce, ciphertext) }.isFailure
            assertTrue(failed, "Wrong-key decryption should fail at iteration $it")
        }
    }

    @Test
    fun aeadDecryptRejectsTamperedCiphertext() {
        repeat(iterations) {
            val key = rng.nextBytes(32)
            val nonce = rng.nextBytes(12)
            val plaintext = rng.nextBytes(rng.nextInt(1, 256))
            val ciphertext = crypto.aeadEncrypt(key, nonce, plaintext)
            val tampered = ciphertext.copyOf()
            val idx = rng.nextInt(tampered.size)
            tampered[idx] = (tampered[idx].toInt() xor 0xFF).toByte()
            val failed = runCatching { crypto.aeadDecrypt(key, nonce, tampered) }.isFailure
            assertTrue(failed, "Tampered ciphertext should fail at iteration $it")
        }
    }

    @Test
    fun aeadDecryptRejectsWrongAad() {
        repeat(iterations) {
            val key = rng.nextBytes(32)
            val nonce = rng.nextBytes(12)
            val plaintext = rng.nextBytes(rng.nextInt(1, 256))
            val aad = rng.nextBytes(rng.nextInt(1, 32))
            val ciphertext = crypto.aeadEncrypt(key, nonce, plaintext, aad)
            val wrongAad = rng.nextBytes(aad.size)
            val failed = runCatching {
                crypto.aeadDecrypt(key, nonce, ciphertext, wrongAad)
            }.isFailure
            assertTrue(failed, "Wrong AAD should fail at iteration $it")
        }
    }

    // ── SHA-256: determinism and avalanche ───────────────────────

    @Test
    fun sha256IsDeterministic() {
        repeat(iterations) {
            val data = rng.nextBytes(rng.nextInt(0, 1024))
            val hash1 = crypto.sha256(data)
            val hash2 = crypto.sha256(data)
            assertContentEquals(hash1, hash2, "SHA-256 not deterministic at iteration $it")
        }
    }

    @Test
    fun sha256ProducesUniqueHashes() {
        val hashes = mutableSetOf<String>()
        repeat(iterations) {
            val data = rng.nextBytes(rng.nextInt(1, 512))
            val hash = crypto.sha256(data).joinToString("") { it.toInt().and(0xFF).toString(16).padStart(2, '0') }
            assertTrue(hashes.add(hash), "SHA-256 collision at iteration $it")
        }
    }

    @Test
    fun sha256SingleBitFlipChangesHash() {
        repeat(iterations) {
            val data = rng.nextBytes(rng.nextInt(1, 256))
            val hash1 = crypto.sha256(data)
            val flipped = data.copyOf()
            val byteIdx = rng.nextInt(flipped.size)
            flipped[byteIdx] = (flipped[byteIdx].toInt() xor (1 shl rng.nextInt(8))).toByte()
            val hash2 = crypto.sha256(flipped)
            assertTrue(
                !hash1.contentEquals(hash2),
                "Single-bit flip should change hash at iteration $it"
            )
        }
    }

    // ── HKDF-SHA256: output length and determinism ──────────────

    @Test
    fun hkdfProducesRequestedLength() {
        repeat(iterations) {
            val ikm = rng.nextBytes(rng.nextInt(16, 64))
            val salt = rng.nextBytes(rng.nextInt(0, 32))
            val info = rng.nextBytes(rng.nextInt(0, 16))
            val length = rng.nextInt(1, 64)
            val derived = crypto.hkdfSha256(ikm, salt, info, length)
            assertEquals(length, derived.size, "HKDF output length wrong at iteration $it")
        }
    }

    @Test
    fun hkdfIsDeterministic() {
        repeat(iterations) {
            val ikm = rng.nextBytes(32)
            val salt = rng.nextBytes(16)
            val info = rng.nextBytes(8)
            val derived1 = crypto.hkdfSha256(ikm, salt, info, 32)
            val derived2 = crypto.hkdfSha256(ikm, salt, info, 32)
            assertContentEquals(derived1, derived2, "HKDF not deterministic at iteration $it")
        }
    }

    @Test
    fun hkdfDifferentInfoProducesDifferentKeys() {
        repeat(iterations) {
            val ikm = rng.nextBytes(32)
            val salt = rng.nextBytes(16)
            val info1 = rng.nextBytes(rng.nextInt(1, 16))
            val info2 = rng.nextBytes(info1.size)
            if (info1.contentEquals(info2)) return@repeat // skip rare collision
            val key1 = crypto.hkdfSha256(ikm, salt, info1, 32)
            val key2 = crypto.hkdfSha256(ikm, salt, info2, 32)
            assertNotEquals(
                key1.toList(), key2.toList(),
                "Different info should produce different keys at iteration $it"
            )
        }
    }

    // ── Key generation: uniqueness ──────────────────────────────

    @Test
    fun generatedEd25519KeyPairsAreUnique() {
        val keys = (0 until iterations).map { crypto.generateEd25519KeyPair().publicKey.toList() }.toSet()
        assertEquals(iterations, keys.size, "Generated Ed25519 keys should all be unique")
    }

    @Test
    fun generatedX25519KeyPairsAreUnique() {
        val keys = (0 until iterations).map { crypto.generateX25519KeyPair().publicKey.toList() }.toSet()
        assertEquals(iterations, keys.size, "Generated X25519 keys should all be unique")
    }
}
