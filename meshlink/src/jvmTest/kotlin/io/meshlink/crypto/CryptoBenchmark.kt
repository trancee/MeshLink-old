package io.meshlink.crypto

import kotlin.system.measureNanoTime
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Microbenchmarks for crypto primitives. Run with:
 *   ./gradlew :meshlink:jvmTest --tests "*CryptoBenchmark*"
 *
 * Iteration count is configurable:
 *   ./gradlew :meshlink:jvmTest --tests "*CryptoBenchmark*" -Pmeshlink.test.iterations=50
 *
 * These are NOT JMH benchmarks — they measure wall-clock time for quick
 * regression detection. For rigorous benchmarking, use kotlinx-benchmark.
 */
class CryptoBenchmark {

    private val iterations: Int = System.getProperty("meshlink.test.iterations")?.toIntOrNull() ?: 10

    // ── Ed25519 ─────────────────────────────────────────────────────

    @Test
    fun ed25519KeyGeneration() {
        // Warm up
        repeat(3) { Ed25519.generateKeyPair() }

        val times = LongArray(iterations)
        for (i in 0 until iterations) {
            times[i] = measureNanoTime { Ed25519.generateKeyPair() }
        }
        report("Ed25519.generateKeyPair", times)
    }

    @Test
    fun ed25519Sign() {
        val keyPair = Ed25519.generateKeyPair()
        val message = ByteArray(256) { it.toByte() }
        // Warm up
        repeat(3) { Ed25519.sign(keyPair.privateKey, message) }

        val times = LongArray(iterations)
        for (i in 0 until iterations) {
            times[i] = measureNanoTime { Ed25519.sign(keyPair.privateKey, message) }
        }
        report("Ed25519.sign (256B msg)", times)
    }

    @Test
    fun ed25519Verify() {
        val keyPair = Ed25519.generateKeyPair()
        val message = ByteArray(256) { it.toByte() }
        val signature = Ed25519.sign(keyPair.privateKey, message)
        // Warm up
        repeat(3) { Ed25519.verify(keyPair.publicKey, message, signature) }

        val times = LongArray(iterations)
        for (i in 0 until iterations) {
            times[i] = measureNanoTime { Ed25519.verify(keyPair.publicKey, message, signature) }
        }
        report("Ed25519.verify (256B msg)", times)
    }

    // ── X25519 ──────────────────────────────────────────────────────

    @Test
    fun x25519KeyGeneration() {
        repeat(3) { X25519.generateKeyPair() }

        val times = LongArray(iterations)
        for (i in 0 until iterations) {
            times[i] = measureNanoTime { X25519.generateKeyPair() }
        }
        report("X25519.generateKeyPair", times)
    }

    @Test
    fun x25519SharedSecret() {
        val alice = X25519.generateKeyPair()
        val bob = X25519.generateKeyPair()
        repeat(3) { X25519.sharedSecret(alice.privateKey, bob.publicKey) }

        val times = LongArray(iterations)
        for (i in 0 until iterations) {
            times[i] = measureNanoTime { X25519.sharedSecret(alice.privateKey, bob.publicKey) }
        }
        report("X25519.sharedSecret", times)
    }

    // ── ChaCha20-Poly1305 ───────────────────────────────────────────

    @Test
    fun chacha20Poly1305Encrypt() {
        val key = ByteArray(32) { it.toByte() }
        val nonce = ByteArray(12) { it.toByte() }
        val plaintext = ByteArray(1024) { it.toByte() }
        val aad = ByteArray(16) { it.toByte() }
        repeat(3) { ChaCha20Poly1305.encrypt(key, nonce, plaintext, aad) }

        val times = LongArray(iterations)
        for (i in 0 until iterations) {
            times[i] = measureNanoTime { ChaCha20Poly1305.encrypt(key, nonce, plaintext, aad) }
        }
        report("ChaCha20Poly1305.encrypt (1KB)", times)
    }

    @Test
    fun chacha20Poly1305Decrypt() {
        val key = ByteArray(32) { it.toByte() }
        val nonce = ByteArray(12) { it.toByte() }
        val plaintext = ByteArray(1024) { it.toByte() }
        val aad = ByteArray(16) { it.toByte() }
        val ciphertext = ChaCha20Poly1305.encrypt(key, nonce, plaintext, aad)
        repeat(3) { ChaCha20Poly1305.decrypt(key, nonce, ciphertext, aad) }

        val times = LongArray(iterations)
        for (i in 0 until iterations) {
            times[i] = measureNanoTime { ChaCha20Poly1305.decrypt(key, nonce, ciphertext, aad) }
        }
        report("ChaCha20Poly1305.decrypt (1KB)", times)
    }

    // ── SHA-256 ─────────────────────────────────────────────────────

    @Test
    fun sha256Hash() {
        val data = ByteArray(1024) { it.toByte() }
        repeat(3) { Sha256.hash(data) }

        val times = LongArray(iterations)
        for (i in 0 until iterations) {
            times[i] = measureNanoTime { Sha256.hash(data) }
        }
        report("Sha256.hash (1KB)", times)
    }

    // ── HKDF-SHA256 ─────────────────────────────────────────────────

    @Test
    fun hkdfDerive() {
        val ikm = ByteArray(32) { it.toByte() }
        val salt = ByteArray(32) { (it + 64).toByte() }
        val info = ByteArray(16) { (it + 128).toByte() }
        repeat(3) { HkdfSha256.derive(ikm, salt, info, 32) }

        val times = LongArray(iterations)
        for (i in 0 until iterations) {
            times[i] = measureNanoTime { HkdfSha256.derive(ikm, salt, info, 32) }
        }
        report("HkdfSha256.derive (32B out)", times)
    }

    // ── Field25519 (micro-level) ────────────────────────────────────

    @Test
    fun field25519Multiply() {
        val a = Field25519.feUnpack(ByteArray(32) { it.toByte() })
        val b = Field25519.feUnpack(ByteArray(32) { (it + 32).toByte() })
        val out = LongArray(10)
        repeat(100) { Field25519.feMul(out, a, b) }

        val innerIter = 1000
        val times = LongArray(iterations)
        for (i in 0 until iterations) {
            times[i] = measureNanoTime {
                repeat(innerIter) { Field25519.feMul(out, a, b) }
            } / innerIter
        }
        report("Field25519.feMul (in-place)", times)
    }

    @Test
    fun field25519Square() {
        val a = Field25519.feUnpack(ByteArray(32) { it.toByte() })
        val out = LongArray(10)
        repeat(100) { Field25519.feSquare(out, a) }

        val innerIter = 1000
        val times = LongArray(iterations)
        for (i in 0 until iterations) {
            times[i] = measureNanoTime {
                repeat(innerIter) { Field25519.feSquare(out, a) }
            } / innerIter
        }
        report("Field25519.feSquare (in-place)", times)
    }

    @Test
    fun field25519Invert() {
        val z = Field25519.feUnpack(ByteArray(32) { it.toByte() })
        val out = LongArray(10)
        repeat(3) { Field25519.feInvert(out, z) }

        val times = LongArray(iterations)
        for (i in 0 until iterations) {
            times[i] = measureNanoTime { Field25519.feInvert(out, z) }
        }
        report("Field25519.feInvert (in-place)", times)
    }

    // ── Full Noise K seal/unseal cycle ──────────────────────────────

    @Test
    fun noiseKSealUnseal() {
        val crypto = PureKotlinCryptoProvider()
        val sealer = NoiseKSealer(crypto)
        val alice = crypto.generateX25519KeyPair()
        val bob = crypto.generateX25519KeyPair()
        val payload = ByteArray(128) { it.toByte() }

        // Warm up
        repeat(3) {
            val sealed = sealer.seal(bob.publicKey, alice.privateKey, payload)
            sealer.unseal(bob.privateKey, alice.publicKey, sealed)
        }

        val times = LongArray(iterations)
        for (i in 0 until iterations) {
            times[i] = measureNanoTime {
                val sealed = sealer.seal(bob.publicKey, alice.privateKey, payload)
                sealer.unseal(bob.privateKey, alice.publicKey, sealed)
            }
        }
        report("NoiseK seal+unseal (128B)", times)
    }

    // ── Reporting ───────────────────────────────────────────────────

    private fun report(name: String, timesNanos: LongArray) {
        val sorted = timesNanos.sorted()
        val median = sorted[sorted.size / 2]
        val p95 = sorted[(sorted.size * 0.95).toInt().coerceAtMost(sorted.size - 1)]
        val min = sorted.first()
        val max = sorted.last()
        val avg = sorted.average()

        println(
            "BENCHMARK | %-40s | n=%-4d | median=%8s | p95=%8s | min=%8s | max=%8s | avg=%8s".format(
                name,
                timesNanos.size,
                formatNanos(median),
                formatNanos(p95),
                formatNanos(min),
                formatNanos(max),
                formatNanos(avg.toLong()),
            )
        )
        // Sanity: all operations should complete (no infinite loops)
        assertTrue(median > 0, "$name: median time should be positive")
    }

    private fun formatNanos(nanos: Long): String = when {
        nanos >= 1_000_000_000 -> "%.2fs".format(nanos / 1_000_000_000.0)
        nanos >= 1_000_000 -> "%.2fms".format(nanos / 1_000_000.0)
        nanos >= 1_000 -> "%.2fus".format(nanos / 1_000.0)
        else -> "${nanos}ns"
    }
}
