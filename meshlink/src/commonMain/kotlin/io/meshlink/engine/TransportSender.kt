package io.meshlink.engine

import io.meshlink.crypto.SecurityEngine
import io.meshlink.diagnostics.DiagnosticCode
import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.diagnostics.Severity
import io.meshlink.transport.BleTransport
import io.meshlink.transport.L2capManager
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.RateLimitPolicy
import io.meshlink.util.RateLimitResult
import io.meshlink.util.toHex
import io.meshlink.util.toKey
import io.meshlink.wire.ControlCodec
import io.meshlink.wire.NackReason
import io.meshlink.wire.WireConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Owns all frame-level transport concerns: aggregate rate limiting,
 * hop-by-hop Noise XX encryption, L2CAP channel preference, GATT
 * fallback, error recording, and NACK encoding.
 *
 * Implements [TransportActions] so it is the single transport
 * implementation for all engines.
 */
internal class TransportSender(
    private val bleTransport: BleTransport,
    private val securityEngine: SecurityEngine?,
    private val l2capManager: L2capManager,
    private val rateLimitPolicy: RateLimitPolicy,
    private val diagnosticSink: DiagnosticSink,
    private val l2capEnabled: Boolean,
) : TransportActions {

    /**
     * Cache of [ByteArrayKey] instances for known peer IDs.
     * Avoids repeated heap allocation in the hot send path.
     */
    private val peerKeyCache = HashMap<Int, ByteArrayKey>(16)

    private fun cachedKey(peerId: ByteArray): ByteArrayKey {
        val hash = peerId.contentHashCode()
        return peerKeyCache.getOrPut(hash) { peerId.toKey() }
    }

    override suspend fun sendFrame(peerId: ByteArray, frame: ByteArray) {
        if (rateLimitPolicy.checkNeighborAggregate(cachedKey(peerId)) is RateLimitResult.Limited) {
            diagnosticSink.emit(
                DiagnosticCode.RATE_LIMIT_HIT,
                Severity.WARN,
                "neighbor aggregate limit exceeded, peer=${peerId.toHex()}"
            )
            return
        }
        // Hop-by-hop Noise XX transport encryption: encrypt the frame
        // if a transport cipher is installed for this peer.
        // Handshake messages (type 0x00) are NOT encrypted — they are
        // part of the Noise XX handshake itself.
        val isHandshake = frame.isNotEmpty() && frame[0] == WireConstants.TYPE_HANDSHAKE
        val encrypted = if (!isHandshake) {
            securityEngine?.transportEncrypt(peerId, frame) ?: frame
        } else {
            frame
        }
        try {
            // Prefer L2CAP channel when available (higher throughput)
            val l2cap = if (l2capEnabled) l2capManager.getChannel(peerId) else null
            if (l2cap != null && l2cap.isOpen) {
                l2cap.write(encrypted)
            } else {
                bleTransport.sendToPeer(peerId, encrypted)
            }
        } catch (e: Exception) {
            rateLimitPolicy.recordTransportFailure()
            diagnosticSink.emit(
                DiagnosticCode.SEND_FAILED,
                Severity.WARN,
                "peer=${peerId.toHex()}, error=${e.message}"
            )
        }
    }

    override suspend fun requestConnectionPriority(peerId: ByteArray, highPriority: Boolean) {
        bleTransport.requestConnectionPriority(peerId, highPriority)
    }

    fun sendNack(
        scope: CoroutineScope,
        peerId: ByteArray,
        messageId: ByteArray,
        reason: NackReason = NackReason.UNKNOWN,
    ) {
        val peerKey = peerId.toKey()
        if (rateLimitPolicy.checkNack(peerKey) is RateLimitResult.Limited) {
            diagnosticSink.emit(
                DiagnosticCode.RATE_LIMIT_HIT,
                Severity.WARN,
                "NACK rate limit exceeded, peer=$peerKey"
            )
            return
        }
        val frame = ControlCodec.encodeNack(messageId, reason)
        scope.launch { sendFrame(peerId, frame) }
    }
}
