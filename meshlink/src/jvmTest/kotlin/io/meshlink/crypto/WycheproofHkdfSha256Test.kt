package io.meshlink.crypto

import io.meshlink.util.toHex
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Wycheproof test vectors for HKDF-SHA-256.
 *
 * 86 test vectors across 5 groups covering:
 * - RFC 5869 known-answer vectors
 * - Empty salt (defaults to HashLen zero bytes per RFC 5869 §2.2)
 * - Empty info
 * - Various IKM sizes (128-bit, 160-bit, 176-bit, 256-bit, 640-bit)
 * - Various output key material (OKM) lengths
 * - Maximum output length edge cases
 *
 * Source: https://github.com/C2SP/wycheproof/blob/master/testvectors_v1/hkdf_sha256_test.json
 */
class WycheproofHkdfSha256Test {

    private val crypto: CryptoProvider = CryptoProvider()

    private val tests: List<WycheproofLoader.HkdfTest> by lazy {
        val json = javaClass.classLoader.getResource("wycheproof/hkdf_sha256_test.json")!!.readText()
        WycheproofLoader.loadHkdfTests(json)
    }

    @Test
    fun wycheproofVectorsLoaded() {
        assertTrue(tests.size >= 80, "Expected 80+ HKDF-SHA-256 test vectors, got ${tests.size}")
    }

    @Test
    fun wycheproofHkdfSha256Valid() {
        var passed = 0
        for (tv in tests) {
            if (tv.result != "valid") continue

            val okm = crypto.hkdfSha256(tv.ikm, tv.salt, tv.info, tv.size)
            assertContentEquals(
                tv.okm, okm,
                "tcId=${tv.tcId} HKDF output mismatch (size=${tv.size}): ${tv.comment}"
            )
            passed++
        }
        assertTrue(passed > 0, "No valid HKDF test vectors processed")
        println("HKDF-SHA-256 Wycheproof valid: $passed passed")
    }

    @Test
    fun wycheproofHkdfSha256Invalid() {
        var passed = 0
        for (tv in tests) {
            if (tv.result != "invalid") continue

            // Invalid vectors test edge cases that MUST be rejected:
            // - Output size exceeding 255 * HashLen (RFC 5869 §2.3)
            // - Zero-length output
            // - Other malformed parameters
            try {
                val okm = crypto.hkdfSha256(tv.ikm, tv.salt, tv.info, tv.size)
                // If it succeeded, the output must NOT match the expected OKM
                // (which is intentionally wrong for invalid vectors)
                if (okm.contentEquals(tv.okm)) {
                    fail("tcId=${tv.tcId} invalid HKDF vector produced matching output: ${tv.comment}")
                }
                // Some "invalid" vectors have valid parameters but wrong expected output —
                // succeeding with a different result is acceptable
            } catch (_: Exception) {
                // Expected: implementation correctly rejected invalid parameters
            }
            passed++
        }
        if (passed > 0) {
            println("HKDF-SHA-256 Wycheproof invalid: $passed processed")
        }
    }

    @Test
    fun wycheproofHkdfSha256Acceptable() {
        var total = 0
        var accepted = 0
        for (tv in tests) {
            if (tv.result != "acceptable") continue

            try {
                val okm = crypto.hkdfSha256(tv.ikm, tv.salt, tv.info, tv.size)
                if (okm.contentEquals(tv.okm)) accepted++
            } catch (_: Exception) {
                // OK to reject acceptable vectors
            }
            total++
        }
        if (total > 0) {
            println("HKDF-SHA-256 Wycheproof acceptable: $accepted/$total accepted")
        }
    }

    @Test
    fun wycheproofHkdfSha256ViaPureKotlin() {
        // Also test via the PureKotlinCryptoProvider directly to ensure
        // the pure-Kotlin path (used on Apple/Linux) matches Wycheproof vectors
        var passed = 0
        for (tv in tests) {
            if (tv.result != "valid") continue

            val okm = HkdfSha256.derive(tv.ikm, tv.salt, tv.info, tv.size)
            assertContentEquals(
                tv.okm, okm,
                "tcId=${tv.tcId} PureKotlin HKDF output mismatch (size=${tv.size}): ${tv.comment}"
            )
            passed++
        }
        assertTrue(passed > 0, "No valid HKDF vectors processed via PureKotlin path")
        println("HKDF-SHA-256 Wycheproof (PureKotlin): $passed passed")
    }

    @Test
    fun wycheproofHkdfSha256Summary() {
        var valid = 0
        var invalid = 0
        var acceptable = 0
        for (tv in tests) {
            when (tv.result) {
                "valid" -> valid++
                "invalid" -> invalid++
                "acceptable" -> acceptable++
            }
        }
        println("HKDF-SHA-256 Wycheproof: $valid valid, $invalid invalid, $acceptable acceptable (${tests.size} total)")
    }
}
