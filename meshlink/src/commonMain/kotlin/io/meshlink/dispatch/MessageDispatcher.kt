package io.meshlink.dispatch

import io.meshlink.config.MeshLinkConfig
import io.meshlink.crypto.RotationResult
import io.meshlink.crypto.SecurityEngine
import io.meshlink.crypto.UnsealResult
import io.meshlink.delivery.AckResult
import io.meshlink.delivery.DeliveryPipeline
import io.meshlink.diagnostics.DiagnosticCode
import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.diagnostics.Severity
import io.meshlink.model.KeyChangeEvent
import io.meshlink.routing.NextHopResult
import io.meshlink.routing.RoutingEngine
import io.meshlink.transfer.ChunkAcceptResult
import io.meshlink.transfer.ChunkData
import io.meshlink.transfer.TransferEngine
import io.meshlink.transfer.TransferUpdate
import io.meshlink.util.AppIdFilter
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.DeliveryOutcome
import io.meshlink.util.PauseManager
import io.meshlink.util.RateLimitPolicy
import io.meshlink.util.RateLimitResult
import io.meshlink.util.toHex
import io.meshlink.util.toKey
import io.meshlink.wire.RotationAnnouncement
import io.meshlink.wire.WireCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/**
 * Dispatches inbound BLE frames to typed handlers.
 *
 * Owns the full inbound pipeline: transport decryption, type dispatch,
 * validation (signatures, replay, loops, rate limits, app-ID filtering),
 * and handler logic. Side-effectful actions are delegated via function-type
 * callbacks.
 */
internal class MessageDispatcher(
    private val securityEngine: SecurityEngine?,
    private val routingEngine: RoutingEngine,
    private val transferEngine: TransferEngine,
    private val deliveryPipeline: DeliveryPipeline,
    private val pauseManager: PauseManager,
    private val diagnosticSink: DiagnosticSink,
    private val localPeerId: ByteArray,
    private val config: MeshLinkConfig,
    private val outboundTracker: OutboundTracker,
    private val rateLimitPolicy: RateLimitPolicy,
    private val appIdFilter: AppIdFilter,
    // Callbacks (replace former DispatchSink interface)
    private val onMessageReceived: suspend (senderId: ByteArray, payload: ByteArray) -> Unit,
    private val onTransferProgress: suspend (messageId: ByteArray, chunksAcked: Int, totalChunks: Int) -> Unit,
    private val onDeliveryConfirmed: suspend (messageId: ByteArray) -> Unit,
    private val onKeyChanged: (KeyChangeEvent) -> Unit,
    private val sendFrame: suspend (peerId: ByteArray, frame: ByteArray) -> Unit,
    private val dispatchChunks: suspend (recipient: ByteArray, chunks: List<ChunkData>, messageId: ByteArray) -> Unit,
    private val onOutboundComplete: (key: ByteArrayKey, messageId: ByteArray) -> Unit,
    private val unwrapPayload: (ByteArray) -> ByteArray = { it },
    private val cryptoDispatcher: CoroutineContext = Dispatchers.Default,
) {
    /** True when crypto is configured. */
    private val cryptoRequired: Boolean get() = securityEngine != null
    suspend fun dispatch(fromPeerId: ByteArray, data: ByteArray) {
        if (data.isEmpty()) return

        // Hop-by-hop Noise XX transport decryption
        val frame = decryptTransportFrame(fromPeerId, data) ?: return
        if (frame.isEmpty()) return

        // Security gate (FIND-02): reject direct transfer messages from
        // peers that haven't completed Noise XX authentication.
        // Routed messages, broadcasts, and routing control are allowed
        // because they may arrive from relay peers.
        // Hello (0x03) and Update (0x04) are neighbor-to-neighbor only (never
        // relayed), so they require an authenticated connection. Allowing them
        // pre-handshake would let a rogue BLE device inject routes and
        // exfiltrate the routing table without authentication.
        val preAuthAllowed = frame[0] == WireCodec.TYPE_HANDSHAKE ||
            frame[0] == WireCodec.TYPE_KEEPALIVE ||
            frame[0] == WireCodec.TYPE_ROUTED_MESSAGE ||
            frame[0] == WireCodec.TYPE_BROADCAST ||
            frame[0] == WireCodec.TYPE_ROTATION
        if (securityEngine != null && !preAuthAllowed) {
            if (!securityEngine.isHandshakeComplete(fromPeerId)) {
                diagnosticSink.emit(
                    DiagnosticCode.MALFORMED_DATA,
                    Severity.WARN,
                    "pre-handshake message rejected:" +
                        " type=0x${frame[0].toUByte().toString(16)}," +
                        " peer=${fromPeerId.toKey()}",
                )
                return
            }
        }

        try {
            when (frame[0]) {
                WireCodec.TYPE_HANDSHAKE -> handleHandshake(fromPeerId, frame)
                WireCodec.TYPE_CHUNK -> handleChunk(fromPeerId, frame)
                WireCodec.TYPE_CHUNK_ACK -> handleChunkAck(frame)
                WireCodec.TYPE_BROADCAST -> handleBroadcast(fromPeerId, frame)
                WireCodec.TYPE_HELLO -> handleHello(fromPeerId, frame)
                WireCodec.TYPE_UPDATE -> handleUpdate(fromPeerId, frame)
                WireCodec.TYPE_ROUTED_MESSAGE -> handleRoutedMessage(fromPeerId, frame)
                WireCodec.TYPE_DELIVERY_ACK -> handleDeliveryAck(frame)
                WireCodec.TYPE_RESUME_REQUEST -> handleResumeRequest(frame)
                WireCodec.TYPE_KEEPALIVE -> handleKeepalive(fromPeerId, frame)
                WireCodec.TYPE_NACK -> { /* NACK received — no-op for now */ }
                WireCodec.TYPE_ROTATION -> handleRotationAnnouncement(fromPeerId, frame)
                else -> {
                    diagnosticSink.emit(
                        DiagnosticCode.UNKNOWN_MESSAGE_TYPE,
                        Severity.WARN,
                        "type=0x${frame[0].toUByte().toString(16).padStart(2, '0')}, size=${frame.size}",
                    )
                }
            }
        } catch (e: Exception) {
            diagnosticSink.emit(
                DiagnosticCode.MALFORMED_DATA,
                Severity.WARN,
                "type=0x${frame[0].toUByte().toString(16)}, size=${frame.size}, error=${e.message}",
            )
        }
    }

    private fun handleKeepalive(fromPeerId: ByteArray, data: ByteArray) {
        WireCodec.decodeKeepalive(data)
        routingEngine.peerSeen(fromPeerId.toKey())
    }

    private suspend fun handleHandshake(fromPeerId: ByteArray, data: ByteArray) {
        val se = securityEngine ?: return
        val response = se.handleHandshakeMessage(fromPeerId, data)
        if (response != null) {
            sendFrame(fromPeerId, response)
        }
    }

    private suspend fun handleHello(fromPeerId: ByteArray, data: ByteArray) {
        val hello = WireCodec.decodeHello(data)
        val updates = routingEngine.handleHello(
            fromPeerId = fromPeerId.toKey(),
            senderSeqNo = hello.seqNo,
        )
        // Send routing table updates back to the new neighbor
        for (update in updates) {
            sendFrame(fromPeerId, update)
        }
    }

    private suspend fun handleUpdate(fromPeerId: ByteArray, data: ByteArray) {
        val update = WireCodec.decodeUpdate(data)
        val destKey = update.destination.toKey()
        val propagatedKey = routingEngine.handleUpdate(
            fromPeerId = fromPeerId.toKey(),
            destination = destKey,
            metric = update.metric,
            seqNo = update.seqNo,
            publicKey = update.publicKey,
        )
        // If a new public key was propagated, register it with the security engine
        if (propagatedKey != null) {
            securityEngine?.registerPeerKey(destKey, propagatedKey)
        }
    }

    private suspend fun handleChunk(fromPeerId: ByteArray, data: ByteArray) {
        val chunk = WireCodec.decodeChunk(data)
        val key = chunk.messageId.toKey()

        val totalChunks = chunk.totalChunks?.toInt()
            ?: transferEngine.getInboundTotalChunks(key)
            ?: run {
                diagnosticSink.emit(
                    DiagnosticCode.MALFORMED_DATA,
                    Severity.WARN,
                    "non-first chunk without prior first chunk",
                )
                return
            }

        val result = transferEngine.onChunkReceived(
            key,
            chunk.sequenceNumber.toInt(),
            totalChunks,
            chunk.payload,
        )

        when (result) {
            is ChunkAcceptResult.Rejected -> {
                diagnosticSink.emit(
                    DiagnosticCode.BUFFER_PRESSURE,
                    Severity.WARN,
                    "inbound session limit reached",
                )
                return
            }
            is ChunkAcceptResult.Ack -> {
                val ack = WireCodec.encodeChunkAck(
                    messageId = chunk.messageId,
                    ackSequence = result.ackSeq.toUShort(),
                    sackBitmask = result.sackBitmask,
                )
                sendFrame(fromPeerId, ack)
            }
            is ChunkAcceptResult.MessageComplete -> {
                val ack = WireCodec.encodeChunkAck(
                    messageId = chunk.messageId,
                    ackSequence = result.ackSeq.toUShort(),
                    sackBitmask = result.sackBitmask,
                )
                sendFrame(fromPeerId, ack)

                if (routingEngine.isDuplicate(key)) return

                val decrypted = withContext(cryptoDispatcher) {
                    unsealPayload(
                        result.reassembledPayload,
                        "chunk reassembly",
                        fromPeerId.toKey(),
                    )
                } ?: return
                onMessageReceived(fromPeerId, unwrapPayload(decrypted))
            }
        }
    }

    private suspend fun handleChunkAck(data: ByteArray) {
        val ack = WireCodec.decodeChunkAck(data)
        val key = ack.messageId.toKey()
        val recipient = outboundTracker.recipient(key)
        val update = transferEngine.onAck(key, ack.ackSequence.toInt(), ack.sackBitmask)
        when (update) {
            is TransferUpdate.Complete -> {
                outboundTracker.removeRecipient(key)
                deliveryPipeline.cancelDeadline(key)
                onOutboundComplete(key, ack.messageId)
                onTransferProgress(ack.messageId, update.ackedCount, update.totalChunks)
                if (deliveryPipeline.recordFailure(key, DeliveryOutcome.CONFIRMED)) {
                    onDeliveryConfirmed(ack.messageId)
                }
            }
            is TransferUpdate.Progress -> {
                onTransferProgress(ack.messageId, update.ackedCount, update.totalChunks)
                if (recipient != null) {
                    dispatchChunks(recipient, update.chunksToSend, ack.messageId)
                }
            }
            is TransferUpdate.Unknown -> {
                onDeliveryConfirmed(ack.messageId)
            }
        }
    }

    private suspend fun handleBroadcast(fromPeerId: ByteArray, data: ByteArray) {
        val broadcast = WireCodec.decodeBroadcast(data)
        val key = broadcast.messageId.toKey()

        if (!checkAppId(key, broadcast.appIdHash)) {
            diagnosticSink.emit(
                DiagnosticCode.APP_ID_REJECTED,
                Severity.WARN,
                "broadcast rejected: appId hash mismatch",
            )
            return
        }

        val signedData = broadcast.messageId + broadcast.origin + broadcast.appIdHash + broadcast.payload
        if (!validateSignature(broadcast.signature, broadcast.signerPublicKey, signedData)) {
            diagnosticSink.emit(
                DiagnosticCode.MALFORMED_DATA,
                Severity.WARN,
                "broadcast rejected: signature verification failed",
            )
            return
        }

        if (routingEngine.isDuplicate(key)) return

        onMessageReceived(broadcast.origin, broadcast.payload)

        if (broadcast.remainingHops > 0u && !pauseManager.isPaused) {
            val reflooded = WireCodec.encodeBroadcast(
                messageId = broadcast.messageId,
                origin = broadcast.origin,
                remainingHops = minOf((broadcast.remainingHops - 1u).toUByte(), config.broadcastTtl),
                appIdHash = broadcast.appIdHash,
                payload = broadcast.payload,
                signature = broadcast.signature,
                signerPublicKey = broadcast.signerPublicKey,
                priority = broadcast.priority,
            )
            val senderId = fromPeerId.toKey()
            val originId = broadcast.origin.toKey()
            for (peerId in routingEngine.allPeerIds()) {
                if (peerId != senderId && checkRelayRate(originId, peerId)) {
                    sendFrame(peerId.bytes, reflooded)
                }
            }
        }
    }

    private suspend fun handleRoutedMessage(fromPeerId: ByteArray, data: ByteArray) {
        val routed = WireCodec.decodeRoutedMessage(data)
        val key = routed.messageId.toKey()
        val originId = routed.origin.toKey()

        if (routingEngine.isDuplicate(key)) return
        if (!checkReplay(key, originId, routed.replayCounter)) return
        if (config.visitedListEnabled && !checkLoop(key, routed.visitedList, originId)) return

        if (routed.destination.contentEquals(localPeerId)) {
            if (!checkInboundRate(originId)) return
            // E2E decryption: drop messages that fail rather than
            // delivering attacker-controlled raw bytes (H1).
            val deliveredPayload = withContext(cryptoDispatcher) {
                unsealOrDrop(
                    routed.payload,
                    routed.origin.toKey(),
                )
            } ?: return
            onMessageReceived(routed.origin, unwrapPayload(deliveredPayload))
            if (config.deliveryAckEnabled) {
                val signed = securityEngine?.sign(routed.messageId + localPeerId)
                val ackFrame = WireCodec.encodeDeliveryAck(
                    routed.messageId,
                    localPeerId,
                    signature = signed?.signature ?: ByteArray(0),
                    signerPublicKey = signed?.signerPublicKey ?: ByteArray(0),
                )
                sendFrame(fromPeerId, ackFrame)
            }
            return
        }

        if (!checkHopLimit(key, routed.hopLimit, originId)) return

        val destId = routed.destination.toKey()
        val nextHop = when (val hop = routingEngine.resolveNextHop(destId)) {
            is NextHopResult.Direct -> routed.destination
            is NextHopResult.ViaRoute -> hop.nextHop.bytes
            is NextHopResult.Unreachable -> return
        }
        val neighborId = nextHop.toKey()
        if (!checkRelayRate(originId, neighborId)) return

        deliveryPipeline.recordReversePath(key, fromPeerId)

        val newVisited = if (config.visitedListEnabled) routed.visitedList + listOf(localPeerId) else emptyList()
        val relayed = WireCodec.encodeRoutedMessage(
            messageId = routed.messageId,
            origin = routed.origin,
            destination = routed.destination,
            hopLimit = (routed.hopLimit - 1u).toUByte(),
            visitedList = newVisited,
            payload = routed.payload,
            replayCounter = routed.replayCounter,
            priority = routed.priority,
        )

        if (pauseManager.isPaused) {
            pauseManager.queueRelay(nextHop, relayed, routed.priority)
        } else {
            sendFrame(nextHop, relayed)
        }
    }

    private suspend fun handleResumeRequest(data: ByteArray) {
        val request = WireCodec.decodeResumeRequest(data)
        diagnosticSink.emit(
            DiagnosticCode.TRANSPORT_MODE_CHANGED,
            Severity.INFO,
            "resume_request: messageId=${request.messageId.toHex()}, bytesReceived=${request.bytesReceived}",
        )
    }

    private suspend fun handleDeliveryAck(data: ByteArray) {
        val ack = WireCodec.decodeDeliveryAck(data)
        val key = ack.messageId.toKey()

        val signedData = ack.messageId + ack.recipientId
        if (!validateSignature(ack.signature, ack.signerPublicKey, signedData)) return

        when (val result = deliveryPipeline.processAck(key)) {
            is AckResult.Confirmed -> {
                onDeliveryConfirmed(ack.messageId)
            }
            is AckResult.ConfirmedAndRelay -> {
                onDeliveryConfirmed(ack.messageId)
                sendFrame(result.relayTo, data)
            }
            is AckResult.Late -> {
                diagnosticSink.emit(
                    DiagnosticCode.LATE_DELIVERY_ACK,
                    Severity.INFO,
                    "messageId=$key",
                )
            }
        }
    }

    private fun handleRotationAnnouncement(fromPeerId: ByteArray, data: ByteArray) {
        val se = securityEngine ?: return
        val msg = RotationAnnouncement.decode(data)
        val peerId = fromPeerId.toKey()
        when (val result = se.handleRotationAnnouncement(peerId, msg)) {
            is RotationResult.Accepted -> onKeyChanged(result.event)
            is RotationResult.Rejected -> diagnosticSink.emit(
                DiagnosticCode.MALFORMED_DATA,
                Severity.WARN,
                "rotation announcement signature verification failed from $peerId",
            )
            is RotationResult.Stale -> diagnosticSink.emit(
                DiagnosticCode.REPLAY_REJECTED,
                Severity.WARN,
                "stale rotation announcement from $peerId",
            )
            is RotationResult.UnknownPeer -> {}
        }
    }

    /**
     * Attempt hop-by-hop Noise XX transport decryption.
     * Returns the decrypted frame, the raw data (if no cipher installed),
     * or null if decryption failed and the message should be dropped.
     */
    private fun decryptTransportFrame(fromPeerId: ByteArray, data: ByteArray): ByteArray? {
        if (securityEngine == null || !securityEngine.hasTransportCipher(fromPeerId)) {
            return data
        }
        val decrypted = securityEngine.transportDecrypt(fromPeerId, data)
        if (decrypted != null) return decrypted
        // Decryption failed — could be a nonce desync or tampered frame.
        // Allow handshake messages through (sent before cipher installed on sender side).
        if (data.isNotEmpty() && data[0] == WireCodec.TYPE_HANDSHAKE) return data
        diagnosticSink.emit(
            DiagnosticCode.DECRYPTION_FAILED,
            Severity.WARN,
            "transport decryption failed, peer=${fromPeerId.toKey()}",
        )
        return null
    }

    // ── Inbound validation (absorbed from InboundValidator) ─────

    private fun validateSignature(
        signature: ByteArray,
        signerPublicKey: ByteArray,
        signedData: ByteArray,
    ): Boolean {
        val se = securityEngine ?: return true
        if (signature.isEmpty()) return false
        return se.verify(signerPublicKey, signedData, signature)
    }

    private fun checkAppId(key: ByteArrayKey, appIdHash: ByteArray): Boolean {
        if (appIdFilter.accepts(appIdHash)) return true
        diagnosticSink.emit(
            DiagnosticCode.APP_ID_REJECTED,
            Severity.INFO,
            "messageId=$key",
        )
        return false
    }

    private fun checkReplay(key: ByteArrayKey, originId: ByteArrayKey, replayCounter: ULong): Boolean {
        if (replayCounter == 0uL) return !(config.requireEncryption && cryptoRequired)
        if (deliveryPipeline.checkReplay(originId, replayCounter)) return true
        diagnosticSink.emit(
            DiagnosticCode.REPLAY_REJECTED,
            Severity.WARN,
            "messageId=$key, origin=$originId, counter=$replayCounter",
        )
        return false
    }

    private fun checkLoop(key: ByteArrayKey, visitedList: List<ByteArray>, originId: ByteArrayKey): Boolean {
        if (visitedList.none { it.contentEquals(localPeerId) }) return true
        diagnosticSink.emit(
            DiagnosticCode.LOOP_DETECTED,
            Severity.WARN,
            "messageId=$key, origin=$originId",
        )
        return false
    }

    private fun checkHopLimit(key: ByteArrayKey, hopLimit: UByte, originId: ByteArrayKey): Boolean {
        if (hopLimit > 0u) return true
        diagnosticSink.emit(
            DiagnosticCode.HOP_LIMIT_EXCEEDED,
            Severity.INFO,
            "messageId=$key, origin=$originId",
        )
        return false
    }

    private fun checkInboundRate(originId: ByteArrayKey): Boolean {
        if (config.inboundRateLimitPerSenderPerMin <= 0) return true
        if (deliveryPipeline.checkInboundRate(originId, config.inboundRateLimitPerSenderPerMin)) return true
        diagnosticSink.emit(
            DiagnosticCode.RATE_LIMIT_HIT,
            Severity.WARN,
            "inbound, origin=$originId",
        )
        return false
    }

    private fun checkRelayRate(originId: ByteArrayKey, neighborId: ByteArrayKey): Boolean {
        if (rateLimitPolicy.checkSenderNeighborRelay(originId, neighborId) is RateLimitResult.Allowed) return true
        diagnosticSink.emit(
            DiagnosticCode.RATE_LIMIT_HIT,
            Severity.WARN,
            "sender-neighbor relay limit exceeded, origin=$originId, neighbor=$neighborId",
        )
        return false
    }

    private fun unsealPayload(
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
                "$context (too short)",
            )
            null
        }
        null -> ciphertext
    }

    private fun unsealOrDrop(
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
                    "routed message decryption failed, dropping (sender=$senderPeerId)",
                )
                null
            }
        }
    }
}
