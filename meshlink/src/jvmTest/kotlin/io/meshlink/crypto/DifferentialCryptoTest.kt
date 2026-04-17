package io.meshlink.crypto

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/**
 * Differential tests comparing [PureKotlinCryptoProvider] against the
 * JVM platform [JvmCryptoProvider] (JCA-backed).
 *
 * These tests generate random inputs and verify both implementations
 * produce identical output for all cryptographic operations. This catches
 * subtle implementation bugs that golden vector tests miss (e.g., incorrect
 * carry propagation in field arithmetic, wrong clamping, endianness errors).
 *
 * JVM-only: runs as part of `jvmTest`. Other platforms cannot compare
 * against JCA.
 *
 * Iteration count is controlled by the `meshlink.test.iterations` system
 * property (default 10 for fast local feedback). CI sets this to 100 for
 * thorough coverage.
 */
class DifferentialCryptoTest {

    private val pure = PureKotlinCryptoProvider()
    private val jca = JvmCryptoProvider()
    private val rng = Random(seed = 42)
    private val iterations = System.getProperty("meshlink.test.iterations")?.toIntOrNull() ?: 10

    // ── Ed25519 sign cross-verify ───────────────────────────────

    @Test
    fun pureKotlinSignaturesVerifyUnderJca() {
        repeat(iterations) {
            val keyPair = pure.generateEd25519KeyPair()
            val data = rng.nextBytes(rng.nextInt(0, 512))
            val sig = pure.sign(keyPair.privateKey, data)
            assertTrue(
                jca.verify(keyPair.publicKey, data, sig),
                "PureKotlin signature should verify under JCA at iteration $it"
            )
        }
    }

    @Test
    fun jcaSignaturesVerifyUnderPureKotlin() {
        repeat(iterations) {
            val keyPair = jca.generateEd25519KeyPair()
            val data = rng.nextBytes(rng.nextInt(0, 512))
            val sig = jca.sign(keyPair.privateKey, data)
            assertTrue(
                pure.verify(keyPair.publicKey, data, sig),
                "JCA signature should verify under PureKotlin at iteration $it"
            )
        }
    }

    // ── X25519 shared secret agreement ──────────────────────────

    @Test
    fun x25519SharedSecretMatchesBetweenProviders() {
        repeat(iterations) {
            // Generate keys with pure, compute shared secret with both
            val alice = pure.generateX25519KeyPair()
            val bob = pure.generateX25519KeyPair()

            val pureSS = pure.x25519SharedSecret(alice.privateKey, bob.publicKey)
            val jcaSS = jca.x25519SharedSecret(alice.privateKey, bob.publicKey)

            assertContentEquals(
                pureSS, jcaSS,
                "X25519 shared secret should match at iteration $it"
            )
        }
    }

    // ── ChaCha20-Poly1305 cross-encrypt/decrypt ─────────────────

    @Test
    fun pureKotlinCiphertextDecryptsUnderJca() {
        repeat(iterations) {
            val key = rng.nextBytes(32)
            val nonce = rng.nextBytes(12)
            val plaintext = rng.nextBytes(rng.nextInt(0, 1024))
            val aad = rng.nextBytes(rng.nextInt(0, 32))

            val ciphertext = pure.aeadEncrypt(key, nonce, plaintext, aad)
            val decrypted = jca.aeadDecrypt(key, nonce, ciphertext, aad)

            assertContentEquals(
                plaintext, decrypted,
                "PureKotlin→JCA AEAD round-trip failed at iteration $it"
            )
        }
    }

    @Test
    fun jcaCiphertextDecryptsUnderPureKotlin() {
        repeat(iterations) {
            val key = rng.nextBytes(32)
            val nonce = rng.nextBytes(12)
            val plaintext = rng.nextBytes(rng.nextInt(0, 1024))
            val aad = rng.nextBytes(rng.nextInt(0, 32))

            val ciphertext = jca.aeadEncrypt(key, nonce, plaintext, aad)
            val decrypted = pure.aeadDecrypt(key, nonce, ciphertext, aad)

            assertContentEquals(
                plaintext, decrypted,
                "JCA→PureKotlin AEAD round-trip failed at iteration $it"
            )
        }
    }

    // ── SHA-256 ─────────────────────────────────────────────────

    @Test
    fun sha256MatchesBetweenProviders() {
        repeat(iterations) {
            val data = rng.nextBytes(rng.nextInt(0, 2048))
            assertContentEquals(
                pure.sha256(data),
                jca.sha256(data),
                "SHA-256 mismatch at iteration $it, len=${data.size}"
            )
        }
    }

    // ── HKDF-SHA256 ─────────────────────────────────────────────

    @Test
    fun hkdfMatchesBetweenProviders() {
        repeat(iterations) {
            val ikm = rng.nextBytes(rng.nextInt(16, 64))
            val salt = rng.nextBytes(rng.nextInt(0, 32))
            val info = rng.nextBytes(rng.nextInt(0, 16))
            val length = rng.nextInt(1, 64)

            assertContentEquals(
                pure.hkdfSha256(ikm, salt, info, length),
                jca.hkdfSha256(ikm, salt, info, length),
                "HKDF mismatch at iteration $it, len=$length"
            )
        }
    }
}
