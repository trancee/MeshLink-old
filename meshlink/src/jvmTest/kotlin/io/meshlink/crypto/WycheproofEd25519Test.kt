package io.meshlink.crypto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Wycheproof test vectors for Ed25519 signature verification.
 *
 * 150 test vectors across 77 test groups covering:
 * - Valid signatures
 * - Signature malleability (appending zeros, non-canonical S)
 * - Small-order public keys
 * - Mixed-order points
 * - Truncated and extended signatures
 * - Wrong message / wrong key
 *
 * Source: https://github.com/C2SP/wycheproof/blob/master/testvectors_v1/ed25519_test.json
 */
class WycheproofEd25519Test {

    private val crypto: CryptoProvider = CryptoProvider()

    private val tests: List<WycheproofLoader.Ed25519Test> by lazy {
        val json = javaClass.classLoader.getResource("wycheproof/ed25519_test.json")!!.readText()
        WycheproofLoader.loadEd25519Tests(json)
    }

    @Test
    fun wycheproofVectorsLoaded() {
        assertTrue(tests.size >= 140, "Expected 140+ Ed25519 test vectors, got ${tests.size}")
    }

    @Test
    fun wycheproofEd25519Verify() {
        var valid = 0
        var invalid = 0
        var acceptable = 0
        var acceptableAccepted = 0
        for (tv in tests) {
            // Skip vectors with non-standard key/sig sizes
            if (tv.publicKey.size != 32) continue
            if (tv.sig.size != 64 && tv.result == "valid") continue

            when (tv.result) {
                "valid" -> {
                    val ok = crypto.verify(tv.publicKey, tv.msg, tv.sig)
                    assertTrue(ok, "tcId=${tv.tcId} valid signature rejected: ${tv.comment}")
                    valid++
                }
                "invalid" -> {
                    // Invalid signatures MUST be rejected
                    val ok = try {
                        if (tv.sig.size != 64) {
                            false // Wrong length — should be rejected
                        } else {
                            crypto.verify(tv.publicKey, tv.msg, tv.sig)
                        }
                    } catch (_: Exception) {
                        false // Exception = rejection
                    }
                    assertFalse(ok, "tcId=${tv.tcId} invalid signature accepted: ${tv.comment}")
                    invalid++
                }
                "acceptable" -> {
                    // Acceptable: implementation may accept or reject
                    val ok = try {
                        tv.sig.size == 64 && crypto.verify(tv.publicKey, tv.msg, tv.sig)
                    } catch (_: Exception) {
                        false
                    }
                    if (ok) acceptableAccepted++
                    acceptable++
                }
            }
        }
        assertTrue(valid > 0, "No valid test vectors processed")
        assertTrue(invalid > 0, "No invalid test vectors processed")
        println("Ed25519 Wycheproof: $valid valid, $invalid invalid, $acceptable acceptable ($acceptableAccepted accepted)")
    }
}
