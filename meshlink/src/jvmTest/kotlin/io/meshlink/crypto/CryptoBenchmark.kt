package io.meshlink.crypto

import kotlin.test.Test
import kotlin.time.Duration
import kotlin.time.measureTime

/**
 * Comprehensive JVM benchmark for MeshLink's pure Kotlin crypto primitives.
 * 
 * Measures performance of all cryptographic operations with different data sizes.
 * Uses deterministic test data for reproducible results.
 * 
 * Run with: ./gradlew :meshlink:jvmTest --tests 'io.meshlink.crypto.CryptoBenchmark'
 */
class CryptoBenchmark {

    @Test
    fun benchmarkAllCryptoPrimitives() {
        println("MeshLink Crypto Primitives Benchmark v1.1")
        println("=====================================")
        println()

        val results = mutableListOf<BenchmarkResult>()

        // Prepare deterministic test data
        val data64 = ByteArray(64) { it.toByte() }
        val data1k = ByteArray(1024) { (it % 256).toByte() }
        val data64k = ByteArray(65536) { (it % 256).toByte() }
        
        val key32 = ByteArray(32) { (it + 0x42).toByte() }
        val key16 = ByteArray(16) { (it + 0x33).toByte() }
        val nonce12 = ByteArray(12) { (it + 0x55).toByte() }
        val salt16 = ByteArray(16) { (it + 0x77).toByte() }
        val info8 = "test_info".encodeToByteArray()
        val aad8 = "test_aad".encodeToByteArray()

        // 1. SHA-256 Benchmarks
        results.addAll(benchmarkSha256(data64, data1k, data64k))
        
        // 2. HMAC-SHA-256 Benchmarks
        results.addAll(benchmarkHmac(key32, data64, data1k))
        
        // 3. HKDF-SHA-256 Benchmarks
        results.addAll(benchmarkHkdf(key32, salt16, info8))
        
        // 4. ChaCha20-Poly1305 Benchmarks
        results.addAll(benchmarkChaCha20Poly1305(key32, nonce12, aad8, data64, data1k, data64k))
        
        // 5. X25519 Benchmarks
        results.addAll(benchmarkX25519())
        
        // 6. Ed25519 Benchmarks
        results.addAll(benchmarkEd25519(data64, data1k))
        
        // 7. Field25519 Micro-benchmarks
        results.addAll(benchmarkField25519())

        // Print summary table
        printSummaryTable(results)
    }

    private fun benchmarkSha256(data64: ByteArray, data1k: ByteArray, data64k: ByteArray): List<BenchmarkResult> {
        println("SHA-256 Benchmarks")
        println("------------------")

        val results = mutableListOf<BenchmarkResult>()

        // Warmup
        repeat(100) { Sha256.hash(data64) }

        // 64 bytes
        val time64 = measureTime {
            repeat(10000) { Sha256.hash(data64) }
        }
        val result64 = BenchmarkResult("SHA-256 (64B)", 10000, time64)
        results.add(result64)
        println(result64.toString())

        // 1KB
        val time1k = measureTime {
            repeat(1000) { Sha256.hash(data1k) }
        }
        val result1k = BenchmarkResult("SHA-256 (1KB)", 1000, time1k)
        results.add(result1k)
        println(result1k.toString())

        // 64KB
        val time64k = measureTime {
            repeat(100) { Sha256.hash(data64k) }
        }
        val result64k = BenchmarkResult("SHA-256 (64KB)", 100, time64k)
        results.add(result64k)
        println(result64k.toString())

        println()
        return results
    }

    private fun benchmarkHmac(key: ByteArray, data64: ByteArray, data1k: ByteArray): List<BenchmarkResult> {
        println("HMAC-SHA-256 Benchmarks")
        println("-----------------------")

        val results = mutableListOf<BenchmarkResult>()

        // Warmup
        repeat(100) { HmacSha256.mac(key, data64) }

        // 64 bytes
        val time64 = measureTime {
            repeat(5000) { HmacSha256.mac(key, data64) }
        }
        val result64 = BenchmarkResult("HMAC-SHA-256 (64B)", 5000, time64)
        results.add(result64)
        println(result64.toString())

        // 1KB
        val time1k = measureTime {
            repeat(1000) { HmacSha256.mac(key, data1k) }
        }
        val result1k = BenchmarkResult("HMAC-SHA-256 (1KB)", 1000, time1k)
        results.add(result1k)
        println(result1k.toString())

        println()
        return results
    }

    private fun benchmarkHkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray): List<BenchmarkResult> {
        println("HKDF-SHA-256 Benchmarks")
        println("-----------------------")

        val results = mutableListOf<BenchmarkResult>()

        // Warmup
        repeat(100) { HkdfSha256.derive(ikm, salt, info, 32) }

        // 32 bytes output
        val time32 = measureTime {
            repeat(2000) { HkdfSha256.derive(ikm, salt, info, 32) }
        }
        val result32 = BenchmarkResult("HKDF-SHA-256 (32B out)", 2000, time32)
        results.add(result32)
        println(result32.toString())

        // 64 bytes output
        val time64 = measureTime {
            repeat(2000) { HkdfSha256.derive(ikm, salt, info, 64) }
        }
        val result64 = BenchmarkResult("HKDF-SHA-256 (64B out)", 2000, time64)
        results.add(result64)
        println(result64.toString())

        println()
        return results
    }

    private fun benchmarkChaCha20Poly1305(
        key: ByteArray, 
        nonce: ByteArray, 
        aad: ByteArray,
        data64: ByteArray, 
        data1k: ByteArray, 
        data64k: ByteArray
    ): List<BenchmarkResult> {
        println("ChaCha20-Poly1305 Benchmarks")
        println("----------------------------")

        val results = mutableListOf<BenchmarkResult>()

        // Warmup
        repeat(100) { 
            val ciphertext = ChaCha20Poly1305.encrypt(key, nonce, data64, aad)
            ChaCha20Poly1305.decrypt(key, nonce, ciphertext, aad)
        }

        // 64 bytes encrypt
        val encTime64 = measureTime {
            repeat(2000) { ChaCha20Poly1305.encrypt(key, nonce, data64, aad) }
        }
        val encResult64 = BenchmarkResult("ChaCha20-Poly1305 Encrypt (64B)", 2000, encTime64)
        results.add(encResult64)
        println(encResult64.toString())

        // 64 bytes decrypt
        val ciphertext64 = ChaCha20Poly1305.encrypt(key, nonce, data64, aad)
        val decTime64 = measureTime {
            repeat(2000) { ChaCha20Poly1305.decrypt(key, nonce, ciphertext64, aad) }
        }
        val decResult64 = BenchmarkResult("ChaCha20-Poly1305 Decrypt (64B)", 2000, decTime64)
        results.add(decResult64)
        println(decResult64.toString())

        // 1KB encrypt
        val encTime1k = measureTime {
            repeat(500) { ChaCha20Poly1305.encrypt(key, nonce, data1k, aad) }
        }
        val encResult1k = BenchmarkResult("ChaCha20-Poly1305 Encrypt (1KB)", 500, encTime1k)
        results.add(encResult1k)
        println(encResult1k.toString())

        // 1KB decrypt
        val ciphertext1k = ChaCha20Poly1305.encrypt(key, nonce, data1k, aad)
        val decTime1k = measureTime {
            repeat(500) { ChaCha20Poly1305.decrypt(key, nonce, ciphertext1k, aad) }
        }
        val decResult1k = BenchmarkResult("ChaCha20-Poly1305 Decrypt (1KB)", 500, decTime1k)
        results.add(decResult1k)
        println(decResult1k.toString())

        // 64KB encrypt
        val encTime64k = measureTime {
            repeat(50) { ChaCha20Poly1305.encrypt(key, nonce, data64k, aad) }
        }
        val encResult64k = BenchmarkResult("ChaCha20-Poly1305 Encrypt (64KB)", 50, encTime64k)
        results.add(encResult64k)
        println(encResult64k.toString())

        // 64KB decrypt
        val ciphertext64k = ChaCha20Poly1305.encrypt(key, nonce, data64k, aad)
        val decTime64k = measureTime {
            repeat(50) { ChaCha20Poly1305.decrypt(key, nonce, ciphertext64k, aad) }
        }
        val decResult64k = BenchmarkResult("ChaCha20-Poly1305 Decrypt (64KB)", 50, decTime64k)
        results.add(decResult64k)
        println(decResult64k.toString())

        println()
        return results
    }

    private fun benchmarkX25519(): List<BenchmarkResult> {
        println("X25519 Benchmarks")
        println("-----------------")

        val results = mutableListOf<BenchmarkResult>()

        // Warmup
        repeat(10) { 
            val kp1 = X25519.generateKeyPair()
            val kp2 = X25519.generateKeyPair()
            X25519.sharedSecret(kp1.privateKey, kp2.publicKey)
        }

        // Key generation
        val keyGenTime = measureTime {
            repeat(500) { X25519.generateKeyPair() }
        }
        val keyGenResult = BenchmarkResult("X25519 Key Generation", 500, keyGenTime)
        results.add(keyGenResult)
        println(keyGenResult.toString())

        // Shared secret computation
        val kp1 = X25519.generateKeyPair()
        val kp2 = X25519.generateKeyPair()
        val sharedSecretTime = measureTime {
            repeat(500) { X25519.sharedSecret(kp1.privateKey, kp2.publicKey) }
        }
        val sharedSecretResult = BenchmarkResult("X25519 Shared Secret", 500, sharedSecretTime)
        results.add(sharedSecretResult)
        println(sharedSecretResult.toString())

        println()
        return results
    }

    private fun benchmarkEd25519(data64: ByteArray, data1k: ByteArray): List<BenchmarkResult> {
        println("Ed25519 Benchmarks")
        println("------------------")

        val results = mutableListOf<BenchmarkResult>()

        // Warmup
        repeat(10) {
            val kp = Ed25519.generateKeyPair()
            val sig = Ed25519.sign(kp.privateKey, data64)
            Ed25519.verify(kp.publicKey, data64, sig)
        }

        // Key generation
        val keyGenTime = measureTime {
            repeat(100) { Ed25519.generateKeyPair() }
        }
        val keyGenResult = BenchmarkResult("Ed25519 Key Generation", 100, keyGenTime)
        results.add(keyGenResult)
        println(keyGenResult.toString())

        val kp = Ed25519.generateKeyPair()

        // Signing 64 bytes
        val signTime64 = measureTime {
            repeat(200) { Ed25519.sign(kp.privateKey, data64) }
        }
        val signResult64 = BenchmarkResult("Ed25519 Sign (64B)", 200, signTime64)
        results.add(signResult64)
        println(signResult64.toString())

        // Signing 1KB
        val signTime1k = measureTime {
            repeat(100) { Ed25519.sign(kp.privateKey, data1k) }
        }
        val signResult1k = BenchmarkResult("Ed25519 Sign (1KB)", 100, signTime1k)
        results.add(signResult1k)
        println(signResult1k.toString())

        // Verification 64 bytes
        val sig64 = Ed25519.sign(kp.privateKey, data64)
        val verifyTime64 = measureTime {
            repeat(100) { Ed25519.verify(kp.publicKey, data64, sig64) }
        }
        val verifyResult64 = BenchmarkResult("Ed25519 Verify (64B)", 100, verifyTime64)
        results.add(verifyResult64)
        println(verifyResult64.toString())

        // Verification 1KB
        val sig1k = Ed25519.sign(kp.privateKey, data1k)
        val verifyTime1k = measureTime {
            repeat(100) { Ed25519.verify(kp.publicKey, data1k, sig1k) }
        }
        val verifyResult1k = BenchmarkResult("Ed25519 Verify (1KB)", 100, verifyTime1k)
        results.add(verifyResult1k)
        println(verifyResult1k.toString())

        println()
        return results
    }

    private fun benchmarkField25519(): List<BenchmarkResult> {
        println("Field25519 Micro-benchmarks")
        println("---------------------------")

        val results = mutableListOf<BenchmarkResult>()

        // Prepare field elements (deterministic)
        val fe1 = LongArray(10) { (it * 123456789L) % (1L shl 25) }
        val fe2 = LongArray(10) { (it * 987654321L) % (1L shl 25) }
        val fe3 = LongArray(10)

        // Warmup
        repeat(1000) {
            Field25519.feMul(fe3, fe1, fe2)
            Field25519.feSquare(fe3, fe1)
        }

        // Field multiplication
        val mulTime = measureTime {
            repeat(50000) { Field25519.feMul(fe3, fe1, fe2) }
        }
        val mulResult = BenchmarkResult("Field25519 Multiplication", 50000, mulTime)
        results.add(mulResult)
        println(mulResult.toString())

        // Field squaring
        val squareTime = measureTime {
            repeat(50000) { Field25519.feSquare(fe3, fe1) }
        }
        val squareResult = BenchmarkResult("Field25519 Squaring", 50000, squareTime)
        results.add(squareResult)
        println(squareResult.toString())

        // Field inversion (much slower, so fewer iterations)
        val invertTime = measureTime {
            repeat(100) { Field25519.feInvert(fe3, fe1) }
        }
        val invertResult = BenchmarkResult("Field25519 Inversion", 100, invertTime)
        results.add(invertResult)
        println(invertResult.toString())

        println()
        return results
    }

    private fun printSummaryTable(results: List<BenchmarkResult>) {
        println("Benchmark Summary")
        println("=================")
        println()
        println("%-35s %12s %12s %12s %12s".format("Operation", "Iterations", "Total Time", "Ops/sec", "Time/op"))
        println("-".repeat(87))

        for (result in results) {
            val opsPerSecFormatted = when {
                result.opsPerSecond >= 1_000_000 -> String.format("%.1fM", result.opsPerSecond / 1_000_000)
                result.opsPerSecond >= 1_000 -> String.format("%.1fK", result.opsPerSecond / 1_000)
                result.opsPerSecond >= 1 -> String.format("%.1f", result.opsPerSecond)
                else -> String.format("%.2f", result.opsPerSecond)
            }
            val timePerOpMs = result.timePerOp.inWholeNanoseconds / 1_000_000.0
            val timePerOpStr = when {
                timePerOpMs >= 1.0 -> String.format("%.3fms", timePerOpMs)
                else -> String.format("%.1fμs", timePerOpMs * 1000.0)
            }
            
            println("%-35s %12d %12s %12s %12s".format(
                result.name,
                result.iterations,
                if (result.totalTime.inWholeMilliseconds > 0) "${result.totalTime.inWholeMilliseconds}ms" else "${result.totalTime.inWholeMicroseconds}μs",
                opsPerSecFormatted,
                timePerOpStr
            ))
        }
        
        println()
        println("Platform: ${System.getProperty("java.version")} on ${System.getProperty("os.name")} ${System.getProperty("os.arch")}")
        println("VM: ${System.getProperty("java.vm.name")} ${System.getProperty("java.vm.version")}")
    }

    private data class BenchmarkResult(
        val name: String,
        val iterations: Int,
        val totalTime: Duration
    ) {
        val opsPerSecond: Double = iterations.toDouble() / (totalTime.inWholeNanoseconds.toDouble() / 1_000_000_000.0)
        val timePerOp: Duration = totalTime / iterations

        override fun toString(): String {
            val timeStr = when {
                totalTime.inWholeSeconds > 0 -> "${String.format("%.1f", totalTime.inWholeMilliseconds / 1000.0)}s"
                totalTime.inWholeMilliseconds > 0 -> "${totalTime.inWholeMilliseconds}ms"
                else -> "${totalTime.inWholeMicroseconds}μs"
            }
            val timePerOpMs = timePerOp.inWholeNanoseconds / 1_000_000.0
            val timePerOpStr = when {
                timePerOpMs >= 1.0 -> "${String.format("%.3f", timePerOpMs)}ms"
                else -> "${String.format("%.1f", timePerOpMs * 1000.0)}μs"
            }
            return "$name: $iterations ops in $timeStr (${formatOps(opsPerSecond)} ops/sec, $timePerOpStr/op)"
        }

        private fun formatOps(ops: Double): String = when {
            ops >= 1_000_000 -> String.format("%.1fM", ops / 1_000_000)
            ops >= 1_000 -> String.format("%.1fK", ops / 1_000)
            ops >= 1 -> String.format("%.1f", ops)
            else -> String.format("%.2f", ops)
        }
    }
}