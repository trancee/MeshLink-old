package io.meshlink.crypto

import io.meshlink.util.toHex
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Wycheproof test vectors for ChaCha20-Poly1305 (AEAD).
 *
 * 325 test vectors covering:
 * - RFC 7539 known-answer tests
 * - Empty plaintext / empty AAD
 * - Modified ciphertext and tag (authentication failure)
 * - Invalid tag sizes and IV lengths
 * - Edge cases in Poly1305 reduction
 *
 * Source: https://github.com/C2SP/wycheproof/blob/master/testvectors_v1/chacha20_poly1305_test.json
 */
class WycheproofChaCha20Test {

    private val crypto: CryptoProvider = CryptoProvider()

    private val tests: List<WycheproofLoader.ChaChaTest> by lazy {
        val json = javaClass.classLoader.getResource("wycheproof/chacha20_poly1305_test.json")!!.readText()
        WycheproofLoader.loadChaChaTests(json)
    }

    @Test
    fun wycheproofVectorsLoaded() {
        assertTrue(tests.size >= 300, "Expected 300+ ChaCha20-Poly1305 test vectors, got ${tests.size}")
    }

    @Test
    fun wycheproofChaCha20Poly1305Encrypt() {
        var valid = 0
        var invalid = 0
        var acceptable = 0
        for (tv in tests) {
            // Skip test vectors with non-standard IV sizes (MeshLink uses 12-byte nonces)
            if (tv.iv.size != 12) continue
            // Skip non-standard key sizes
            if (tv.key.size != 32) continue

            when (tv.result) {
                "valid" -> {
                    val ctWithTag = crypto.aeadEncrypt(tv.key, tv.iv, tv.msg, tv.aad)
                    val ct = ctWithTag.copyOfRange(0, ctWithTag.size - 16)
                    val tag = ctWithTag.copyOfRange(ctWithTag.size - 16, ctWithTag.size)
                    assertContentEquals(tv.ct, ct, "tcId=${tv.tcId} ciphertext mismatch: ${tv.comment}")
                    assertContentEquals(tv.tag, tag, "tcId=${tv.tcId} tag mismatch: ${tv.comment}")
                    valid++
                }
                "invalid" -> {
                    // For invalid vectors, decryption MUST fail
                    try {
                        crypto.aeadDecrypt(tv.key, tv.iv, tv.ct + tv.tag, tv.aad)
                        fail("tcId=${tv.tcId} invalid vector should fail decryption: ${tv.comment}")
                    } catch (_: Exception) {
                        // Expected: authentication failure
                    }
                    invalid++
                }
                "acceptable" -> {
                    // Acceptable: allowed to succeed or fail
                    acceptable++
                }
            }
        }
        assertTrue(valid > 0, "No valid test vectors processed")
        assertTrue(invalid > 0, "No invalid test vectors processed")
        println("ChaCha20-Poly1305 Wycheproof: $valid valid, $invalid invalid, $acceptable acceptable")
    }

    @Test
    fun wycheproofChaCha20Poly1305Decrypt() {
        var passed = 0
        for (tv in tests) {
            if (tv.iv.size != 12 || tv.key.size != 32) continue
            if (tv.result != "valid") continue

            val plaintext = crypto.aeadDecrypt(tv.key, tv.iv, tv.ct + tv.tag, tv.aad)
            assertContentEquals(tv.msg, plaintext, "tcId=${tv.tcId} decrypt mismatch: ${tv.comment}")
            passed++
        }
        assertTrue(passed > 0, "No valid decrypt vectors processed")
    }
}
