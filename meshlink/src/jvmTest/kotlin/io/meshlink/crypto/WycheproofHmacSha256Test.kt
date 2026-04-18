package io.meshlink.crypto

import io.meshlink.util.toHex
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Wycheproof test vectors for HMAC-SHA-256.
 *
 * 174 test vectors across 6 groups covering:
 * - Standard key sizes (128-bit, 256-bit, 520-bit)
 * - Full-length tags (256-bit) and truncated tags (128-bit)
 * - Empty messages and short messages
 * - Tag truncation attacks (modified tags that still validate under truncation)
 *
 * MeshLink's HMAC-SHA-256 always produces a full 32-byte (256-bit) tag,
 * so vectors with tagSize < 256 are tested by truncating the computed tag
 * to match the expected output length.
 *
 * Source: https://github.com/C2SP/wycheproof/blob/master/testvectors_v1/hmac_sha256_test.json
 */
class WycheproofHmacSha256Test {

    private val tests: List<WycheproofLoader.HmacTest> by lazy {
        val json = javaClass.classLoader.getResource("wycheproof/hmac_sha256_test.json")!!.readText()
        WycheproofLoader.loadHmacTests(json)
    }

    @Test
    fun wycheproofVectorsLoaded() {
        assertTrue(tests.size >= 170, "Expected 170+ HMAC-SHA-256 test vectors, got ${tests.size}")
    }

    @Test
    fun wycheproofHmacSha256Valid() {
        var passed = 0
        for (tv in tests) {
            if (tv.result != "valid") continue

            val fullTag = HmacSha256.mac(tv.key, tv.msg)
            val tagBytes = tv.tagSize / 8

            // Truncate computed tag to match the expected tag length
            val truncatedTag = fullTag.copyOfRange(0, tagBytes)
            assertContentEquals(
                tv.tag, truncatedTag,
                "tcId=${tv.tcId} HMAC tag mismatch (tagSize=${tv.tagSize}): ${tv.comment}"
            )
            passed++
        }
        assertTrue(passed > 0, "No valid HMAC test vectors processed")
        println("HMAC-SHA-256 Wycheproof valid: $passed passed")
    }

    @Test
    fun wycheproofHmacSha256Invalid() {
        var passed = 0
        for (tv in tests) {
            if (tv.result != "invalid") continue

            val fullTag = HmacSha256.mac(tv.key, tv.msg)
            val tagBytes = tv.tagSize / 8
            val truncatedTag = fullTag.copyOfRange(0, tagBytes)

            // Invalid vectors: the computed tag MUST NOT match the provided tag.
            // This verifies that the implementation correctly detects tampered
            // tags and does not silently accept modified authentication codes.
            val tagsMatch = truncatedTag.contentEquals(tv.tag)
            if (tagsMatch) {
                fail("tcId=${tv.tcId} invalid HMAC tag was accepted: ${tv.comment}")
            }
            passed++
        }
        assertTrue(passed > 0, "No invalid HMAC test vectors processed")
        println("HMAC-SHA-256 Wycheproof invalid: $passed rejected")
    }

    @Test
    fun wycheproofHmacSha256Acceptable() {
        var total = 0
        var accepted = 0
        for (tv in tests) {
            if (tv.result != "acceptable") continue

            val fullTag = HmacSha256.mac(tv.key, tv.msg)
            val tagBytes = tv.tagSize / 8
            val truncatedTag = fullTag.copyOfRange(0, tagBytes)

            if (truncatedTag.contentEquals(tv.tag)) accepted++
            total++
        }
        println("HMAC-SHA-256 Wycheproof acceptable: $accepted/$total accepted")
    }

    @Test
    fun wycheproofHmacSha256Summary() {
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
        println("HMAC-SHA-256 Wycheproof: $valid valid, $invalid invalid, $acceptable acceptable (${tests.size} total)")
    }
}
