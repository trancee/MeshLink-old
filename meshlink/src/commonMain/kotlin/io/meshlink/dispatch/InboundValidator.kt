package io.meshlink.dispatch

import io.meshlink.config.MeshLinkConfig
import io.meshlink.crypto.SecurityEngine
import io.meshlink.crypto.UnsealResult
import io.meshlink.delivery.DeliveryPipeline
import io.meshlink.diagnostics.DiagnosticCode
import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.diagnostics.Severity
import io.meshlink.util.AppIdFilter
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.RateLimitPolicy
import io.meshlink.util.RateLimitResult

/**
 * Stateless inbound message validation: signatures, replay protection,
 * loop detection, hop limits, rate limits, app-ID filtering, and E2E
 * decryption (unseal-or-drop).
 *
 * Extracted from the dispatch layer to keep message-type handlers focused
 * on orchestration rather than cross-cutting validation concerns
 * (Separation of Concerns, Single Responsibility).
 */
internal class InboundValidator(
    private val securityEngine: SecurityEngine?,
    private val deliveryPipeline: DeliveryPipeline,
    private val diagnosticSink: DiagnosticSink,
    private val config: MeshLinkConfig,
    private val rateLimitPolicy: RateLimitPolicy,
    private val appIdFilter: AppIdFilter,
    private val localPeerId: ByteArray,
) {

    /** True when crypto is configured. */
    val cryptoRequired: Boolean get() = securityEngine != null

    fun validateSignature(
        signature: ByteArray,
        signerPublicKey: ByteArray,
        signedData: ByteArray,
    ): Boolean {
        val se = securityEngine ?: return true
        if (signature.isEmpty()) return false
        return se.verify(signerPublicKey, signedData, signature)
    }

    /**
     * Validate that [signature] over [signedData] is valid AND that
     * [signerPublicKey] matches the pinned Ed25519 broadcast key for
     * [claimedOrigin]. Returns false if:
     *   - the signature is invalid, OR
     *   - we have a pinned broadcast key for the origin and it doesn't match.
     *
     * If no broadcast key is pinned (legacy peer or unknown peer), falls
     * back to basic signature validation only.
     */
    fun validateIdentityBoundSignature(
        signature: ByteArray,
        signerPublicKey: ByteArray,
        signedData: ByteArray,
        claimedOrigin: ByteArrayKey,
    ): Boolean {
        if (!validateSignature(signature, signerPublicKey, signedData)) return false
        val se = securityEngine ?: return true
        val pinnedKey = se.getPinnedBroadcastKey(claimedOrigin) ?: return true
        return pinnedKey.contentEquals(signerPublicKey)
    }

    fun checkAppId(key: ByteArrayKey, appIdHash: ByteArray): Boolean {
        if (appIdFilter.accepts(appIdHash)) return true
        diagnosticSink.emit(
            DiagnosticCode.APP_ID_REJECTED,
            Severity.INFO,
        ) { "messageId=$key" }
        return false
    }

    fun checkReplay(key: ByteArrayKey, originId: ByteArrayKey, replayCounter: ULong): Boolean {
        if (replayCounter == 0uL) return !(config.requireEncryption && cryptoRequired)
        if (deliveryPipeline.checkReplay(originId, replayCounter)) return true
        diagnosticSink.emit(
            DiagnosticCode.REPLAY_REJECTED,
            Severity.WARN,
        ) { "messageId=$key, origin=$originId, counter=$replayCounter" }
        return false
    }

    fun checkLoop(key: ByteArrayKey, visitedList: List<ByteArray>, originId: ByteArrayKey): Boolean {
        if (visitedList.none { it.contentEquals(localPeerId) }) return true
        diagnosticSink.emit(
            DiagnosticCode.LOOP_DETECTED,
            Severity.WARN,
        ) { "messageId=$key, origin=$originId" }
        return false
    }

    fun checkHopLimit(key: ByteArrayKey, hopLimit: UByte, originId: ByteArrayKey): Boolean {
        if (hopLimit > 0u) return true
        diagnosticSink.emit(
            DiagnosticCode.HOP_LIMIT_EXCEEDED,
            Severity.INFO,
        ) { "messageId=$key, origin=$originId" }
        return false
    }

    fun checkInboundRate(originId: ByteArrayKey): Boolean {
        if (config.inboundRateLimitPerSenderPerMin <= 0) return true
        if (deliveryPipeline.checkInboundRate(originId, config.inboundRateLimitPerSenderPerMin)) return true
        diagnosticSink.emit(
            DiagnosticCode.RATE_LIMIT_HIT,
            Severity.WARN,
        ) { "inbound, origin=$originId" }
        return false
    }

    fun checkRelayRate(originId: ByteArrayKey, neighborId: ByteArrayKey): Boolean {
        if (rateLimitPolicy.checkSenderNeighborRelay(originId, neighborId) is RateLimitResult.Allowed) return true
        diagnosticSink.emit(
            DiagnosticCode.RATE_LIMIT_HIT,
            Severity.WARN,
        ) { "sender-neighbor relay limit exceeded, origin=$originId, neighbor=$neighborId" }
        return false
    }

    /**
     * Attempt E2E unseal; return plaintext on success, null on failure.
     * Logs a diagnostic with the given [context] on decryption failure.
     */
    fun unsealPayload(
        ciphertext: ByteArray,
        context: String,
        senderPeerId: ByteArrayKey? = null,
    ): ByteArray? = when (val ur = securityEngine?.unseal(ciphertext, senderPeerId)) {
        is UnsealResult.Decrypted -> ur.plaintext
        is UnsealResult.Failed -> {
            diagnosticSink.emit(DiagnosticCode.DECRYPTION_FAILED, Severity.WARN, context)
            null
        }
        is UnsealResult.TooShort -> {
            diagnosticSink.emit(
                DiagnosticCode.DECRYPTION_FAILED,
                Severity.WARN,
            ) { "$context (too short)" }
            null
        }
        null -> ciphertext
    }

    /**
     * Unseal a routed message payload; drop (return null) on any decryption
     * failure rather than delivering attacker-controlled raw bytes (H1).
     */
    fun unsealOrDrop(
        ciphertext: ByteArray,
        senderPeerId: ByteArrayKey? = null,
    ): ByteArray? {
        val se = securityEngine ?: return ciphertext
        return when (val ur = se.unseal(ciphertext, senderPeerId)) {
            is UnsealResult.Decrypted -> ur.plaintext
            is UnsealResult.Failed,
            is UnsealResult.TooShort -> {
                diagnosticSink.emit(
                    DiagnosticCode.DECRYPTION_FAILED,
                    Severity.WARN,
                ) { "routed message decryption failed, dropping (sender=$senderPeerId)" }
                null
            }
        }
    }
}
