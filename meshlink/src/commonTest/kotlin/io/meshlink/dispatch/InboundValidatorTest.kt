package io.meshlink.dispatch

import io.meshlink.config.MeshLinkConfig
import io.meshlink.crypto.CryptoProvider
import io.meshlink.crypto.SecurityEngine
import io.meshlink.delivery.DeliveryPipeline
import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.util.AppIdFilter
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.RateLimitPolicy
import io.meshlink.util.toKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Boundary tests for [InboundValidator]. Tests each validation gate
 * in isolation through the public interface.
 */
class InboundValidatorTest {

    private val localPeerId = ByteArray(12) { 0xAA.toByte() }
    private val remotePeerId = ByteArray(12) { 0xBB.toByte() }

    private fun key(s: String) = ByteArrayKey(s.encodeToByteArray())

    private fun validator(
        config: MeshLinkConfig = MeshLinkConfig(requireEncryption = false),
        securityEngine: SecurityEngine? = null,
        appId: String? = null,
    ): InboundValidator {
        val diagnosticSink = DiagnosticSink(enabled = false)
        return InboundValidator(
            securityEngine = securityEngine,
            deliveryPipeline = DeliveryPipeline(diagnosticSink = diagnosticSink),
            diagnosticSink = diagnosticSink,
            config = config,
            rateLimitPolicy = RateLimitPolicy(config),
            appIdFilter = AppIdFilter(appId),
            localPeerId = localPeerId,
        )
    }

    // ── Replay ─────────────────────────────────────────────────

    @Test
    fun replayCounterZeroAcceptedWhenEncryptionNotRequired() {
        val v = validator(config = MeshLinkConfig(requireEncryption = false))
        assertTrue(v.checkReplay(key("msg1"), key("origin"), 0uL))
    }

    @Test
    fun replayCounterZeroRejectedWhenEncryptionRequired() {
        val crypto = CryptoProvider()
        val se = SecurityEngine(crypto)
        val v = validator(
            config = MeshLinkConfig(requireEncryption = true),
            securityEngine = se,
        )
        assertTrue(!v.checkReplay(key("msg1"), key("origin"), 0uL))
    }

    @Test
    fun freshReplayCounterAccepted() {
        val v = validator()
        assertTrue(v.checkReplay(key("msg1"), key("origin"), 1uL))
    }

    @Test
    fun duplicateReplayCounterRejected() {
        val v = validator()
        v.checkReplay(key("msg1"), key("origin"), 5uL)
        assertTrue(!v.checkReplay(key("msg2"), key("origin"), 5uL))
    }

    // ── Loop detection ─────────────────────────────────────────

    @Test
    fun loopDetectedWhenLocalPeerInVisitedList() {
        val v = validator()
        val visited = listOf(remotePeerId, localPeerId)
        assertTrue(!v.checkLoop(key("msg"), visited, key("origin")))
    }

    @Test
    fun noLoopWhenLocalPeerNotInVisitedList() {
        val v = validator()
        val visited = listOf(remotePeerId)
        assertTrue(v.checkLoop(key("msg"), visited, key("origin")))
    }

    // ── Hop limit ──────────────────────────────────────────────

    @Test
    fun hopLimitZeroRejected() {
        val v = validator()
        assertTrue(!v.checkHopLimit(key("msg"), 0u, key("origin")))
    }

    @Test
    fun hopLimitPositiveAccepted() {
        val v = validator()
        assertTrue(v.checkHopLimit(key("msg"), 5u, key("origin")))
    }

    // ── App ID filtering ───────────────────────────────────────

    @Test
    fun appIdMatchAccepted() {
        val v = validator(appId = "myapp")
        val hash = AppIdFilter.hash("myapp")
        assertTrue(v.checkAppId(key("msg"), hash))
    }

    @Test
    fun appIdMismatchRejected() {
        val v = validator(appId = "myapp")
        val wrongHash = AppIdFilter.hash("otherapp")
        assertTrue(!v.checkAppId(key("msg"), wrongHash))
    }

    @Test
    fun nullAppIdAcceptsEverything() {
        val v = validator(appId = null)
        val anyHash = ByteArray(8) { 0x42 }
        assertTrue(v.checkAppId(key("msg"), anyHash))
    }

    // ── Unseal or drop (H1 hardening) ──────────────────────────

    @Test
    fun unsealOrDropReturnsPlaintextWhenNoCrypto() {
        val v = validator(securityEngine = null)
        val data = "hello".encodeToByteArray()
        val result = v.unsealOrDrop(data)
        assertNotNull(result)
        assertEquals("hello", result.decodeToString())
    }

    @Test
    fun unsealOrDropReturnsNullOnDecryptionFailure() {
        val crypto = CryptoProvider()
        val se = SecurityEngine(crypto)
        val v = validator(securityEngine = se)
        // Garbage ciphertext should fail decryption → null
        val garbage = ByteArray(64) { 0xFF.toByte() }
        val result = v.unsealOrDrop(garbage)
        assertNull(result)
    }

    // ── Signature validation ───────────────────────────────────

    @Test
    fun emptySignatureRejected() {
        val crypto = CryptoProvider()
        val se = SecurityEngine(crypto)
        val v = validator(securityEngine = se)
        assertTrue(!v.validateSignature(ByteArray(0), ByteArray(32), "data".encodeToByteArray()))
    }

    @Test
    fun signatureAcceptedWithoutCrypto() {
        val v = validator(securityEngine = null)
        // When no security engine, all signatures are "valid" (plaintext mode)
        assertTrue(v.validateSignature(ByteArray(0), ByteArray(0), ByteArray(0)))
    }

    // ── Inbound rate limiting ────────────────────────────────

    @Test
    fun inboundRateUnlimitedWhenLimitZero() {
        val v = validator(config = MeshLinkConfig(
            requireEncryption = false,
            inboundRateLimitPerSenderPerMin = 0,
        ))
        assertTrue(v.checkInboundRate(key("origin")))
    }

    @Test
    fun inboundRateAcceptedUnderLimit() {
        val v = validator(config = MeshLinkConfig(
            requireEncryption = false,
            inboundRateLimitPerSenderPerMin = 100,
        ))
        assertTrue(v.checkInboundRate(key("origin")))
    }

    // ── Relay rate limiting ─────────────────────────────────

    @Test
    fun relayRateAcceptedWhenAllowed() {
        val v = validator()
        assertTrue(v.checkRelayRate(key("origin"), key("neighbor")))
    }

    // ── unsealPayload (E2E unseal with context) ─────────────

    @Test
    fun unsealPayloadReturnsPlaintextWithoutCrypto() {
        val v = validator(securityEngine = null)
        val data = "payload".encodeToByteArray()
        val result = v.unsealPayload(data, "test")
        assertNotNull(result)
        assertEquals("payload", result.decodeToString())
    }

    @Test
    fun unsealPayloadReturnsNullOnDecryptionFailure() {
        val crypto = CryptoProvider()
        val se = SecurityEngine(crypto)
        val v = validator(securityEngine = se)
        // Garbage: large enough to not be "too short" but still undecryptable
        val garbage = ByteArray(64) { 0xFF.toByte() }
        val result = v.unsealPayload(garbage, "test-context")
        assertNull(result)
    }

    @Test
    fun unsealPayloadReturnsNullOnTooShort() {
        val crypto = CryptoProvider()
        val se = SecurityEngine(crypto)
        val v = validator(securityEngine = se)
        // Too short for any envelope
        val tooShort = ByteArray(2) { 0x01 }
        val result = v.unsealPayload(tooShort, "test-context")
        assertNull(result)
    }

    // ── cryptoRequired property ─────────────────────────────

    @Test
    fun cryptoRequiredFalseWithoutSecurityEngine() {
        val v = validator(securityEngine = null)
        assertTrue(!v.cryptoRequired)
    }

    @Test
    fun cryptoRequiredTrueWithSecurityEngine() {
        val crypto = CryptoProvider()
        val se = SecurityEngine(crypto)
        val v = validator(securityEngine = se)
        assertTrue(v.cryptoRequired)
    }
}
