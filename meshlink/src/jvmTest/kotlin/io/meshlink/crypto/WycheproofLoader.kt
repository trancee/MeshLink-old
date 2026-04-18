package io.meshlink.crypto

import io.meshlink.util.toHex

/**
 * Minimal JSON parser for Wycheproof test vector files.
 * Only supports the subset needed: objects, arrays, strings, numbers, booleans.
 * No external dependencies — the project has no JSON library.
 */
internal object WycheproofLoader {

    data class ChaChaTest(
        val tcId: Int,
        val comment: String,
        val key: ByteArray,
        val iv: ByteArray,
        val aad: ByteArray,
        val msg: ByteArray,
        val ct: ByteArray,
        val tag: ByteArray,
        val result: String,
    )

    data class X25519Test(
        val tcId: Int,
        val comment: String,
        val publicKey: ByteArray,
        val privateKey: ByteArray,
        val shared: ByteArray,
        val result: String,
        val flags: List<String>,
    )

    data class Ed25519Test(
        val tcId: Int,
        val comment: String,
        val publicKey: ByteArray,
        val msg: ByteArray,
        val sig: ByteArray,
        val result: String,
    )

    data class HmacTest(
        val tcId: Int,
        val comment: String,
        val key: ByteArray,
        val msg: ByteArray,
        val tag: ByteArray,
        val result: String,
        val tagSize: Int,
    )

    data class HkdfTest(
        val tcId: Int,
        val comment: String,
        val ikm: ByteArray,
        val salt: ByteArray,
        val info: ByteArray,
        val size: Int,
        val okm: ByteArray,
        val result: String,
        val flags: List<String>,
    )

    fun loadChaChaTests(json: String): List<ChaChaTest> {
        val tests = mutableListOf<ChaChaTest>()
        val groups = extractArrayBlocks(json, "tests")
        for (group in groups) {
            for (testBlock in extractObjectBlocks(group)) {
                tests.add(
                    ChaChaTest(
                        tcId = extractInt(testBlock, "tcId"),
                        comment = extractString(testBlock, "comment"),
                        key = hexToBytes(extractString(testBlock, "key")),
                        iv = hexToBytes(extractString(testBlock, "iv")),
                        aad = hexToBytes(extractString(testBlock, "aad")),
                        msg = hexToBytes(extractString(testBlock, "msg")),
                        ct = hexToBytes(extractString(testBlock, "ct")),
                        tag = hexToBytes(extractString(testBlock, "tag")),
                        result = extractString(testBlock, "result"),
                    )
                )
            }
        }
        return tests
    }

    fun loadX25519Tests(json: String): List<X25519Test> {
        val tests = mutableListOf<X25519Test>()
        val groups = extractArrayBlocks(json, "tests")
        for (group in groups) {
            for (testBlock in extractObjectBlocks(group)) {
                tests.add(
                    X25519Test(
                        tcId = extractInt(testBlock, "tcId"),
                        comment = extractString(testBlock, "comment"),
                        publicKey = hexToBytes(extractString(testBlock, "public")),
                        privateKey = hexToBytes(extractString(testBlock, "private")),
                        shared = hexToBytes(extractString(testBlock, "shared")),
                        result = extractString(testBlock, "result"),
                        flags = extractStringArray(testBlock, "flags"),
                    )
                )
            }
        }
        return tests
    }

    fun loadEd25519Tests(json: String): List<Ed25519Test> {
        val tests = mutableListOf<Ed25519Test>()
        // Ed25519 has per-group public keys
        val groupBlocks = extractGroupBlocks(json)
        for (groupBlock in groupBlocks) {
            val pkBlock = extractNestedObject(groupBlock, "publicKey")
            val pk = hexToBytes(extractString(pkBlock, "pk"))
            val testsBlock = extractArrayBlocks(groupBlock, "tests")
            for (testArray in testsBlock) {
                for (testBlock in extractObjectBlocks(testArray)) {
                    tests.add(
                        Ed25519Test(
                            tcId = extractInt(testBlock, "tcId"),
                            comment = extractString(testBlock, "comment"),
                            publicKey = pk,
                            msg = hexToBytes(extractString(testBlock, "msg")),
                            sig = hexToBytes(extractString(testBlock, "sig")),
                            result = extractString(testBlock, "result"),
                        )
                    )
                }
            }
        }
        return tests
    }

    fun loadHmacTests(json: String): List<HmacTest> {
        val tests = mutableListOf<HmacTest>()
        val groupBlocks = extractGroupBlocks(json)
        for (groupBlock in groupBlocks) {
            val tagSize = extractInt(groupBlock, "tagSize")
            val testsBlocks = extractArrayBlocks(groupBlock, "tests")
            for (testArray in testsBlocks) {
                for (testBlock in extractObjectBlocks(testArray)) {
                    tests.add(
                        HmacTest(
                            tcId = extractInt(testBlock, "tcId"),
                            comment = extractString(testBlock, "comment"),
                            key = hexToBytes(extractString(testBlock, "key")),
                            msg = hexToBytes(extractString(testBlock, "msg")),
                            tag = hexToBytes(extractString(testBlock, "tag")),
                            result = extractString(testBlock, "result"),
                            tagSize = tagSize,
                        )
                    )
                }
            }
        }
        return tests
    }

    fun loadHkdfTests(json: String): List<HkdfTest> {
        val tests = mutableListOf<HkdfTest>()
        val groupBlocks = extractGroupBlocks(json)
        for (groupBlock in groupBlocks) {
            val testsBlocks = extractArrayBlocks(groupBlock, "tests")
            for (testArray in testsBlocks) {
                for (testBlock in extractObjectBlocks(testArray)) {
                    tests.add(
                        HkdfTest(
                            tcId = extractInt(testBlock, "tcId"),
                            comment = extractString(testBlock, "comment"),
                            ikm = hexToBytes(extractString(testBlock, "ikm")),
                            salt = hexToBytes(extractString(testBlock, "salt")),
                            info = hexToBytes(extractString(testBlock, "info")),
                            size = extractInt(testBlock, "size"),
                            okm = hexToBytes(extractString(testBlock, "okm")),
                            result = extractString(testBlock, "result"),
                            flags = extractStringArray(testBlock, "flags"),
                        )
                    )
                }
            }
        }
        return tests
    }

    // ── Minimal JSON extraction helpers ───────────────────────────

    private fun extractString(block: String, key: String): String {
        val pattern = "\"$key\"\\s*:\\s*\"([^\"]*)\""
        val match = Regex(pattern).find(block)
        return match?.groupValues?.get(1) ?: ""
    }

    private fun extractInt(block: String, key: String): Int {
        val pattern = "\"$key\"\\s*:\\s*(\\d+)"
        val match = Regex(pattern).find(block)
        return match?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    private fun extractStringArray(block: String, key: String): List<String> {
        val pattern = "\"$key\"\\s*:\\s*\\[([^\\]]*)\\]"
        val match = Regex(pattern).find(block)
        val content = match?.groupValues?.get(1) ?: return emptyList()
        return Regex("\"([^\"]+)\"").findAll(content).map { it.groupValues[1] }.toList()
    }

    private fun extractArrayBlocks(json: String, key: String): List<String> {
        val results = mutableListOf<String>()
        val searchKey = "\"$key\""
        var searchFrom = 0
        while (true) {
            val keyIdx = json.indexOf(searchKey, searchFrom)
            if (keyIdx < 0) break
            val colonIdx = json.indexOf(':', keyIdx + searchKey.length)
            if (colonIdx < 0) break
            val bracketIdx = json.indexOf('[', colonIdx)
            if (bracketIdx < 0) break
            val end = findMatchingBracket(json, bracketIdx, '[', ']')
            results.add(json.substring(bracketIdx, end + 1))
            searchFrom = end + 1
        }
        return results
    }

    private fun extractObjectBlocks(arrayJson: String): List<String> {
        val results = mutableListOf<String>()
        var i = 0
        while (i < arrayJson.length) {
            if (arrayJson[i] == '{') {
                val end = findMatchingBracket(arrayJson, i, '{', '}')
                results.add(arrayJson.substring(i, end + 1))
                i = end + 1
            } else {
                i++
            }
        }
        return results
    }

    private fun extractGroupBlocks(json: String): List<String> {
        val groupsArray = extractArrayBlocks(json, "testGroups").firstOrNull() ?: return emptyList()
        return extractObjectBlocks(groupsArray)
    }

    private fun extractNestedObject(block: String, key: String): String {
        val searchKey = "\"$key\""
        val keyIdx = block.indexOf(searchKey)
        if (keyIdx < 0) return ""
        val braceIdx = block.indexOf('{', keyIdx + searchKey.length)
        if (braceIdx < 0) return ""
        val end = findMatchingBracket(block, braceIdx, '{', '}')
        return block.substring(braceIdx, end + 1)
    }

    private fun findMatchingBracket(s: String, start: Int, open: Char, close: Char): Int {
        var depth = 0
        var inString = false
        var escape = false
        for (i in start until s.length) {
            val c = s[i]
            if (escape) {
                escape = false
                continue
            }
            if (c == '\\') {
                escape = true
                continue
            }
            if (c == '"') {
                inString = !inString
                continue
            }
            if (inString) continue
            if (c == open) depth++
            if (c == close) depth--
            if (depth == 0) return i
        }
        return s.length - 1
    }

    private fun hexToBytes(hex: String): ByteArray {
        if (hex.isEmpty()) return ByteArray(0)
        return ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}
