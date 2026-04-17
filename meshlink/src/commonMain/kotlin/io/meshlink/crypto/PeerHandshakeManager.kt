package io.meshlink.crypto

import io.meshlink.diagnostics.DiagnosticCode
import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.diagnostics.Severity
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.diagnosticPeerId
import io.meshlink.util.toKey
import io.meshlink.util.zeroize
import io.meshlink.wire.ControlCodec

/**
 * Manages Noise XX handshakes for multiple peers.
 * Each peer connection gets its own handshake state machine.
 *
 * Messages are raw Noise XX bytes — callers are responsible for
 * wrapping/unwrapping with [ControlCodec.encodeHandshake]/[ControlCodec.decodeHandshake].
 */
internal class PeerHandshakeManager(
    private val crypto: CryptoProvider,
    private val localStaticKeyPair: CryptoKeyPair,
    private val localPeerId: ByteArray,
    private val localPayload: ByteArray = byteArrayOf(),
    private val diagnosticSink: DiagnosticSink? = null,
    /** When true, peer IDs in diagnostics are hashed to prevent traffic analysis. */
    private val redactPeerIds: Boolean = false,
) {
    // peerId → handshake state machine
    private val handshakes = mutableMapOf<ByteArrayKey, NoiseXXHandshake>()

    // peerId → completed session keys
    private val sessionKeys = mutableMapOf<ByteArrayKey, NoiseXXHandshake.HandshakeResult>()

    /**
     * Initiate a handshake with the given peer (we are the initiator).
     * Returns the first handshake message (msg1) to send.
     */
    fun initiateHandshake(peerId: ByteArray, payload: ByteArray = byteArrayOf()): ByteArray? {
        val key = peerId.toKey()
        if (sessionKeys.containsKey(key)) return null // already complete
        if (handshakes.containsKey(key)) return null // already in progress (e.g. responding)

        val peerLabel = diagnosticPeerId(peerId, redactPeerIds)
        diagnosticSink?.emit(
            DiagnosticCode.HANDSHAKE_EVENT,
            Severity.INFO,
            "initiating Noise XX handshake (role=initiator, peer=$peerLabel…)",
        )
        val hs = NoiseXXHandshake.initiator(crypto, localStaticKeyPair)
        handshakes[key] = hs
        val msg1 = hs.writeMessage(payload)
        diagnosticSink?.emit(
            DiagnosticCode.HANDSHAKE_EVENT,
            Severity.INFO,
            "→ msg1 sent (step=0, ${msg1.size}B ephemeral key, peer=$peerLabel…)",
        )
        return ControlCodec.encodeHandshake(step = 0u, noiseMessage = msg1)
    }

    /**
     * Handle an incoming handshake message from a peer.
     * Returns the response message to send back, or null if handshake is complete.
     */
    fun handleIncoming(fromPeerId: ByteArray, wireData: ByteArray): ByteArray? {
        val key = fromPeerId.toKey()
        val peerLabel = diagnosticPeerId(fromPeerId, redactPeerIds)
        val hsMsg = ControlCodec.decodeHandshake(wireData)

        // If we receive a step-0 message but already have an in-progress initiator
        // handshake for this peer, both sides raced to initiate. Use deterministic
        // tie-breaking: the peer with the higher ID stays as initiator, the lower
        // one yields and becomes the responder.
        // On collision (both sides sent step-0), compare the raw step-0
        // messages to deterministically decide who stays initiator.
        // Using the message bytes ensures both sides compare the same values
        // regardless of how peer IDs are formatted.
        if (hsMsg.step.toInt() == 0 && key in handshakes) {
            val theirMsg = hsMsg.noiseMessage
            val ourHs = handshakes[key]!!
            // Compare our ephemeral public key with theirs.
            // The ephemeral keys are unique per handshake and are embedded
            // in the step-0 Noise message (first 32 bytes = ephemeral key).
            val ourEphemeral = ourHs.localEphemeralPublicKey
            val weWin = if (ourEphemeral != null && theirMsg.size >= 32) {
                compareUnsignedBytes(ourEphemeral, theirMsg.copyOfRange(0, 32)) > 0
            } else {
                compareUnsignedBytes(localPeerId, fromPeerId) > 0
            }
            if (weWin) {
                diagnosticSink?.emit(
                    DiagnosticCode.HANDSHAKE_EVENT,
                    Severity.INFO,
                    "⚠ handshake collision — keeping initiator role (peer=$peerLabel…)",
                )
                return null
            }
            // They have the higher ID — yield to responder.
            // Drop our initiator state. The winning peer (B) will drive the
            // handshake from their side. We process B's msg1 as a fresh
            // responder below. Any stale messages from B responding to our
            // old msg1 will fail readMessage and be dropped by the catch.
            diagnosticSink?.emit(
                DiagnosticCode.HANDSHAKE_EVENT,
                Severity.INFO,
                "⚠ handshake collision — yielding to responder role (peer=$peerLabel…)",
            )
            handshakes.remove(key)
            // Fall through to create a fresh responder below
        }

        val isNewResponder = key !in handshakes

        // If we receive step-0 for a peer that already has completed session keys,
        // the peer has restarted. Clear old keys so stale encrypted messages from
        // the previous session don't interfere with the new handshake.
        if (isNewResponder && hsMsg.step.toInt() == 0 && key in sessionKeys) {
            sessionKeys.remove(key)?.let { result ->
                zeroize(result.sendKey)
                zeroize(result.receiveKey)
                zeroize(result.sessionSecret)
            }
            diagnosticSink?.emit(
                DiagnosticCode.HANDSHAKE_EVENT,
                Severity.INFO,
                "peer restarted — cleared old session keys (peer=$peerLabel…)",
            )
        }

        val hs = handshakes.getOrPut(key) {
            NoiseXXHandshake.responder(crypto, localStaticKeyPair)
        }

        val role = if (isNewResponder && hsMsg.step.toInt() == 0) "responder" else "initiator"
        diagnosticSink?.emit(
            DiagnosticCode.HANDSHAKE_EVENT,
            Severity.INFO,
            "← msg received (step=${hsMsg.step}, ${hsMsg.noiseMessage.size}B, role=$role, peer=$peerLabel…)",
        )

        // Read the incoming message. Catch decryption failures from stale
        // messages (e.g. leftover GATT data from a previous session after restart).
        try {
            hs.readMessage(hsMsg.noiseMessage)
        } catch (_: Exception) {
            diagnosticSink?.emit(
                DiagnosticCode.HANDSHAKE_EVENT,
                Severity.WARN,
                "ignoring bad handshake message (stale data?) for peer=$peerLabel\u2026",
            )
            return null
        }

        if (hs.isComplete) {
            sessionKeys[key] = hs.finalize()
            hs.destroy()
            handshakes.remove(key)
            diagnosticSink?.emit(
                DiagnosticCode.HANDSHAKE_EVENT,
                Severity.INFO,
                "✅ handshake complete (role=$role, peer=$peerLabel…) — session keys derived",
            )
            return null
        }

        // Write our response (responder sends localPayload in msg2, initiator in msg3)
        val response = hs.writeMessage(localPayload)
        val responseStep = hsMsg.step.toInt() + 1

        diagnosticSink?.emit(
            DiagnosticCode.HANDSHAKE_EVENT,
            Severity.INFO,
            "→ msg sent (step=$responseStep, ${response.size}B, role=$role, peer=$peerLabel…)",
        )

        if (hs.isComplete) {
            sessionKeys[key] = hs.finalize()
            hs.destroy()
            handshakes.remove(key)
            diagnosticSink?.emit(
                DiagnosticCode.HANDSHAKE_EVENT,
                Severity.INFO,
                "✅ handshake complete after response (role=$role, peer=$peerLabel…) — session keys derived",
            )
        }

        return ControlCodec.encodeHandshake(step = responseStep.toUByte(), noiseMessage = response)
    }

    /** Whether the handshake with this peer is complete. */
    fun isComplete(peerId: ByteArray): Boolean = peerId.toKey() in sessionKeys

    /** Whether a handshake with this peer is currently in progress. */
    fun isInProgress(peerId: ByteArray): Boolean = peerId.toKey() in handshakes

    /** Clear handshake and session state for a single peer. */
    fun clearPeer(peerId: ByteArray) {
        val key = peerId.toKey()
        handshakes.remove(key)?.destroy()
        sessionKeys.remove(key)?.let { result ->
            zeroize(result.sendKey)
            zeroize(result.receiveKey)
            zeroize(result.sessionSecret)
        }
    }

    /** Clear all handshake and session state. Called on mesh stop. */
    fun clear() {
        handshakes.values.forEach { it.destroy() }
        handshakes.clear()
        sessionKeys.values.forEach { result ->
            zeroize(result.sendKey)
            zeroize(result.receiveKey)
            zeroize(result.sessionSecret)
        }
        sessionKeys.clear()
    }

    /** Get session keys for a peer, or null if handshake not complete. */
    fun getSessionKeys(peerId: ByteArray): NoiseXXHandshake.HandshakeResult? =
        sessionKeys[peerId.toKey()]

    /** Get the peer's handshake payload, or null if handshake not complete. */
    fun getPeerPayload(peerId: ByteArray): ByteArray? =
        sessionKeys[peerId.toKey()]?.peerPayload

    companion object {
        /**
         * Unsigned lexicographic byte-array comparison.
         * Returns positive if [a] > [b], negative if [a] < [b], 0 if equal.
         */
        internal fun compareUnsignedBytes(a: ByteArray, b: ByteArray): Int {
            val len = minOf(a.size, b.size)
            for (i in 0 until len) {
                val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
                if (diff != 0) return diff
            }
            return a.size - b.size
        }
    }
}
