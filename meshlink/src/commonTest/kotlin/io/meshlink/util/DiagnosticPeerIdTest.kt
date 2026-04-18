package io.meshlink.util

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DiagnosticPeerIdTest {

    @Test
    fun diagnosticPeerIdWithRedactFalseReturnsFirstEightHexChars() {
        val peerId = ByteArray(12) { (0xAB).toByte() }
        val result = diagnosticPeerId(peerId, redact = false)
        assertEquals("abababab", result)
    }

    @Test
    fun diagnosticPeerIdWithRedactTrueReturnsHashPrefix() {
        val peerId = ByteArray(12) { (0xAB).toByte() }
        val result = diagnosticPeerId(peerId, redact = true)
        assertTrue(result.startsWith("#"), "Redacted peer ID should start with '#'")
        assertEquals(5, result.length, "Redacted peer ID should be '#' + 4 hex chars")
    }
}
