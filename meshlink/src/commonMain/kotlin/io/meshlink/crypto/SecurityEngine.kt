package io.meshlink.crypto

import io.meshlink.diagnostics.DiagnosticCode
import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.diagnostics.Severity
import io.meshlink.model.KeyChangeEvent
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.constantTimeEquals
import io.meshlink.util.toKey
import io.meshlink.util.zeroize
import io.meshlink.wire.RotationAnnouncement
import io.meshlink.wire.WireConstants

/**
 * Consolidates security operations: E2E encryption/decryption, signature
 * signing/verification, Noise XX handshake management, and peer key lifecycle.
 *
 * Hides: per-peer key maps, NoiseKSealer mechanics, handshake state machines,
 * and the "try unseal, fallback to plaintext" pattern.
 */
internal class SecurityEngine(
    private val crypto: CryptoProvider,
    localPeerId: ByteArray = ByteArray(0),
    private val handshakePayload: ByteArray = byteArrayOf(),
    private val clock: () -> Long = { 0L },
    private val rotationFreshnessWindowMillis: Long = 30_000L,
    private val diagnosticSink: DiagnosticSink? = null,
    redactPeerIds: Boolean = false,
    existingKeyPair: CryptoKeyPair? = null,
) {
    private var localKeyPair: CryptoKeyPair = existingKeyPair ?: crypto.generateX25519KeyPair()
    private var broadcastKeyPair: CryptoKeyPair = crypto.generateEd25519KeyPair()
    private var sealer: NoiseKSealer = NoiseKSealer(crypto)

    // Append local broadcast Ed25519 public key to the handshake payload.
    // Legacy peers decode only the first 5 bytes; expanded peers get the full 37.
    private val expandedPayload: ByteArray = if (handshakePayload.size >= HandshakePayload.LEGACY_SIZE) {
        handshakePayload + broadcastKeyPair.publicKey
    } else {
        handshakePayload
    }

    private val peerPublicKeys = mutableMapOf<ByteArrayKey, ByteArray>()
    private val sessionSecrets = mutableMapOf<ByteArrayKey, ByteArray>()
    private val transportCiphers = mutableMapOf<ByteArrayKey, TransportCipher>()
    private val lastRotationTimestampMillis = mutableMapOf<ByteArrayKey, ULong>()
    private val peerIdentityBundles = mutableMapOf<ByteArrayKey, PeerIdentityBundle>()

    private val handshakeManager = PeerHandshakeManager(
        crypto,
        localKeyPair,
        // Use the key hash as localPeerId for deterministic tie-breaking.
        // Both peers derive each other's ID from the advertisement key hash,
        // so the tie-breaker must use the same ID space.
        localPeerId = crypto.sha256(localKeyPair.publicKey).copyOfRange(0, 12),
        localPayload = expandedPayload,
        diagnosticSink = diagnosticSink,
        redactPeerIds = redactPeerIds,
    )

    // --- Public key accessors ---

    val localPublicKey: ByteArray get() = localKeyPair.publicKey
    val localBroadcastPublicKey: ByteArray get() = broadcastKeyPair.publicKey

    fun peerPublicKey(peerId: ByteArrayKey): ByteArray? = peerPublicKeys[peerId]

    // --- E2E encryption ---

    fun seal(recipientId: ByteArrayKey, payload: ByteArray): SealResult {
        val recipientKey = peerPublicKeys[recipientId]
            ?: return SealResult.UnknownRecipient
        val sessionSecret = sessionSecrets[recipientId]
        return SealResult.Sealed(
            sealer.seal(recipientKey, localKeyPair.privateKey, payload, sessionSecret)
        )
    }

    fun unseal(payload: ByteArray, senderPeerId: ByteArrayKey? = null): UnsealResult {
        if (payload.size < WireConstants.MIN_SEALED_SIZE) return UnsealResult.TooShort(payload)
        val senderKey = senderPeerId?.let { peerPublicKeys[it] }
        val sessionSecret = senderPeerId?.let { sessionSecrets[it] }

        // Try with session secret + sender key (full Noise K authentication)
        if (senderKey != null && sessionSecret != null) {
            try {
                return UnsealResult.Decrypted(
                    sealer.unseal(localKeyPair.privateKey, senderKey, payload, sessionSecret)
                )
            } catch (_: IllegalArgumentException) {
                // AEAD auth failure (PureKotlinCryptoProvider) — fall through to try without session
            } catch (_: Exception) {
                // Platform AEAD failures (e.g. JCA AEADBadTagException) are not
                // IllegalArgumentException in KMP. Broad catch is intentional here.
            }
        }

        // Try with sender key only (no session — still authenticates sender via DH(s,rs))
        if (senderKey != null) {
            return try {
                UnsealResult.Decrypted(
                    sealer.unseal(localKeyPair.privateKey, senderKey, payload)
                )
            } catch (_: IllegalArgumentException) {
                UnsealResult.Failed(payload)
            } catch (_: Exception) {
                // Platform AEAD failures (e.g. JCA AEADBadTagException) are not
                // IllegalArgumentException in KMP. Broad catch is intentional here.
                UnsealResult.Failed(payload)
            }
        }

        // No sender key available — cannot decrypt (standard Noise K requires sender key)
        return UnsealResult.Failed(payload)
    }

    // --- Signatures ---

    fun sign(data: ByteArray): SignedPayload {
        val signature = crypto.sign(broadcastKeyPair.privateKey, data)
        return SignedPayload(signature, broadcastKeyPair.publicKey)
    }

    fun verify(signerPublicKey: ByteArray, data: ByteArray, signature: ByteArray): Boolean =
        crypto.verify(signerPublicKey, data, signature)

    // --- Handshake ---

    fun handleHandshakeMessage(fromPeerId: ByteArray, wireData: ByteArray): ByteArray? {
        val response = handshakeManager.handleIncoming(fromPeerId, wireData)
        registerCompletedHandshakeKey(fromPeerId)
        return response
    }

    fun initiateHandshake(peerId: ByteArray): ByteArray? {
        val response = handshakeManager.initiateHandshake(peerId, handshakePayload)
        registerCompletedHandshakeKey(peerId)
        return response
    }

    private fun registerCompletedHandshakeKey(peerId: ByteArray) {
        val key = peerId.toKey()
        if (peerPublicKeys.containsKey(key)) return
        val result = handshakeManager.getSessionKeys(peerId) ?: return

        // Duplicate identity detection
        checkDuplicateKey(key, result.remoteStaticKey)

        peerPublicKeys[key] = result.remoteStaticKey
        sessionSecrets[key] = result.sessionSecret
        // Extract remote Ed25519 broadcast key from expanded handshake payload
        val remotePayload = handshakeManager.getPeerPayload(peerId)
        val remoteEd25519Key = if (remotePayload != null && remotePayload.size >= HandshakePayload.EXTENDED_SIZE) {
            remotePayload.copyOfRange(HandshakePayload.LEGACY_SIZE, HandshakePayload.EXTENDED_SIZE)
        } else {
            null // Legacy peer — no broadcast key trust
        }
        peerIdentityBundles[key] = PeerIdentityBundle(result.remoteStaticKey, remoteEd25519Key)
        // Install transport cipher for hop-by-hop encryption
        transportCiphers[key]?.destroy()
        transportCiphers[key] = TransportCipher(crypto, result.sendKey, result.receiveKey)
    }

    // --- Hop-by-hop transport encryption ---

    /**
     * Encrypt a frame for hop-by-hop transport to [peerId].
     * Returns null if no transport cipher is installed (handshake not complete).
     */
    fun transportEncrypt(peerId: ByteArray, frame: ByteArray): ByteArray? {
        val cipher = transportCiphers[peerId.toKey()] ?: return null
        return cipher.encrypt(frame)
    }

    /**
     * Decrypt a frame received from [peerId].
     * Returns null if no transport cipher is installed or decryption fails.
     */
    fun transportDecrypt(peerId: ByteArray, frame: ByteArray): ByteArray? {
        val cipher = transportCiphers[peerId.toKey()] ?: return null
        return try {
            cipher.decrypt(frame)
        } catch (_: Exception) {
            null
        }
    }

    /** Whether a transport cipher is installed for this peer. */
    fun hasTransportCipher(peerId: ByteArray): Boolean =
        peerId.toKey() in transportCiphers

    fun isHandshakeComplete(peerId: ByteArray): Boolean =
        handshakeManager.isComplete(peerId)

    fun isHandshakeInProgress(peerId: ByteArray): Boolean =
        handshakeManager.isInProgress(peerId)

    /**
     * Returns the decoded [HandshakePayload] received from the peer during
     * Noise XX handshake, or null if the handshake is not complete.
     */
    fun peerHandshakePayload(peerId: ByteArray): HandshakePayload? {
        val raw = handshakeManager.getPeerPayload(peerId) ?: return null
        return if (raw.size >= HandshakePayload.LEGACY_SIZE) {
            HandshakePayload.decode(raw)
        } else {
            null
        }
    }

    // --- Replay protection ---
    // Note: Replay guards are independent of crypto (pure counter-based) and remain
    // in MeshLink. SecurityEngine does not own replay protection.

    // --- Peer key management ---

    fun registerPeerKey(peerId: ByteArrayKey, publicKey: ByteArray): KeyRegistrationResult {
        val previousKey = peerPublicKeys[peerId]
        if (previousKey != null && previousKey.constantTimeEquals(publicKey)) {
            return KeyRegistrationResult.Unchanged
        }

        // Duplicate identity detection
        checkDuplicateKey(peerId, publicKey)

        peerPublicKeys[peerId] = publicKey
        return if (previousKey != null) {
            KeyRegistrationResult.Changed(previousKey)
        } else {
            KeyRegistrationResult.New
        }
    }

    /**
     * Return the pinned Ed25519 broadcast key for [peerId], or null if
     * the peer has no pinned broadcast key (legacy handshake or unknown peer).
     */
    fun getPinnedBroadcastKey(peerId: ByteArrayKey): ByteArray? =
        peerIdentityBundles[peerId]?.ed25519Key

    fun handleRotationAnnouncement(
        fromPeerId: ByteArrayKey,
        announcement: RotationAnnouncement.RotationMessage,
    ): RotationResult {
        val signablePayload = RotationAnnouncement.buildSignablePayload(
            announcement.oldX25519Key,
            announcement.newX25519Key,
            announcement.oldEd25519Key,
            announcement.newEd25519Key,
            announcement.timestampMillis,
        )
        if (!crypto.verify(announcement.oldEd25519Key, signablePayload, announcement.signature)) {
            return RotationResult.Rejected
        }

        // Timestamp freshness: reject if outside ±window of current time
        val now = clock().toULong()
        val ts = announcement.timestampMillis
        if (now > ts && (now - ts) > rotationFreshnessWindowMillis.toULong()) {
            return RotationResult.Stale
        }
        if (ts > now && (ts - now) > rotationFreshnessWindowMillis.toULong()) {
            return RotationResult.Stale
        }

        // Reject if timestamp is not newer than the last seen rotation from this peer
        val lastTs = lastRotationTimestampMillis[fromPeerId]
        if (lastTs != null && ts <= lastTs) {
            return RotationResult.Stale
        }

        val knownKey = peerPublicKeys[fromPeerId]
            ?: return RotationResult.UnknownPeer
        if (!knownKey.constantTimeEquals(announcement.oldX25519Key)) {
            return RotationResult.Rejected
        }
        // Phase 1: Also verify Ed25519 key matches pinned bundle
        val bundle = peerIdentityBundles[fromPeerId]
        if (bundle?.ed25519Key != null && !bundle.ed25519Key.constantTimeEquals(announcement.oldEd25519Key)) {
            return RotationResult.Rejected
        }
        peerPublicKeys[fromPeerId] = announcement.newX25519Key
        lastRotationTimestampMillis[fromPeerId] = ts
        // Update identity bundle with new keys from rotation
        peerIdentityBundles[fromPeerId] = PeerIdentityBundle(
            x25519Key = announcement.newX25519Key,
            ed25519Key = announcement.newEd25519Key,
        )
        return RotationResult.Accepted(
            KeyChangeEvent(
                peerId = fromPeerId.bytes,
                previousKey = announcement.oldX25519Key.copyOf(),
                newKey = announcement.newX25519Key.copyOf(),
            )
        )
    }

    // --- Identity rotation ---

    /**
     * Result of an identity rotation containing old and new key material
     * needed to build the rotation announcement wire message.
     */
    data class IdentityRotation(
        val oldX25519PublicKey: ByteArray,
        val newX25519PublicKey: ByteArray,
        val oldEd25519PublicKey: ByteArray,
        val newEd25519PublicKey: ByteArray,
        val oldEd25519PrivateKey: ByteArray,
    ) {
        // Constant-time: prevents timing side-channel leaks about key material.
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is IdentityRotation) return false
            return oldX25519PublicKey.constantTimeEquals(other.oldX25519PublicKey) &&
                newX25519PublicKey.constantTimeEquals(other.newX25519PublicKey) &&
                oldEd25519PublicKey.constantTimeEquals(other.oldEd25519PublicKey) &&
                newEd25519PublicKey.constantTimeEquals(other.newEd25519PublicKey) &&
                oldEd25519PrivateKey.constantTimeEquals(other.oldEd25519PrivateKey)
        }

        override fun hashCode(): Int {
            var result = oldX25519PublicKey.contentHashCode()
            result = 31 * result + newX25519PublicKey.contentHashCode()
            result = 31 * result + oldEd25519PublicKey.contentHashCode()
            result = 31 * result + newEd25519PublicKey.contentHashCode()
            return result
        }
    }

    fun rotateIdentity(): IdentityRotation {
        val oldX25519Pub = localKeyPair.publicKey.copyOf()
        val oldEd25519Pub = broadcastKeyPair.publicKey.copyOf()
        val oldEd25519Priv = broadcastKeyPair.privateKey.copyOf()

        // Security: zeroize old key material before replacing.
        // Reduces the window for memory-dump attacks.
        localKeyPair.privateKey.zeroize()
        broadcastKeyPair.privateKey.zeroize()
        localKeyPair = crypto.generateX25519KeyPair()
        sealer = NoiseKSealer(crypto)
        broadcastKeyPair = crypto.generateEd25519KeyPair()
        // Clear stale session state from old identity.
        // IMPORTANT: use clearSessionState() — NOT clear() — because clear()
        // also zeroizes localKeyPair/broadcastKeyPair, which now point to the
        // NEW keys we just generated. (FIND-01)
        clearSessionState()

        return IdentityRotation(
            oldX25519PublicKey = oldX25519Pub,
            newX25519PublicKey = localKeyPair.publicKey.copyOf(),
            oldEd25519PublicKey = oldEd25519Pub,
            newEd25519PublicKey = broadcastKeyPair.publicKey.copyOf(),
            oldEd25519PrivateKey = oldEd25519Priv,
        )
    }

    /** Emit [DiagnosticCode.DUPLICATE_IDENTITY] if [publicKey] is already registered for a different peer. */
    private fun checkDuplicateKey(peerId: ByteArrayKey, publicKey: ByteArray) {
        for ((existingPeer, existingKey) in peerPublicKeys) {
            if (existingPeer != peerId && existingKey.constantTimeEquals(publicKey)) {
                diagnosticSink?.emit(
                    DiagnosticCode.DUPLICATE_IDENTITY,
                    Severity.WARN,
                ) { "same public key from peer=$peerId and peer=$existingPeer" }
                return
            }
        }
    }

    // --- State management ---

    /** Clear handshake and session state for a single peer (e.g. on disconnect). */
    fun clearPeer(peerId: ByteArray) {
        handshakeManager.clearPeer(peerId)
        val key = peerId.toKey()
        sessionSecrets.remove(key)?.zeroize()
        peerPublicKeys.remove(key)?.zeroize()
        transportCiphers.remove(key)?.destroy()
        lastRotationTimestampMillis.remove(key)
        peerIdentityBundles.remove(key)
    }

    /**
     * Remove rotation timestamps for peers not in [activePeers].
     * Prevents historical rotation timestamps from accumulating for
     * peers that have disconnected without an explicit [clearPeer] call.
     * Returns the number of stale entries evicted.
     */
    fun sweepStaleRotationTimestamps(activePeers: Set<ByteArrayKey>): Int {
        val stale = lastRotationTimestampMillis.keys.filter { it !in activePeers }
        for (key in stale) lastRotationTimestampMillis.remove(key)
        return stale.size
    }

    /**
     * Clear peer session state (handshakes, session secrets, transport ciphers)
     * WITHOUT zeroizing local identity keys. Used during identity rotation where
     * the new keys must survive. (FIND-01)
     */
    fun clearSessionState() {
        handshakeManager.clear()
        sessionSecrets.values.forEach { it.zeroize() }
        peerPublicKeys.values.forEach { it.zeroize() }
        transportCiphers.values.forEach { it.destroy() }
        peerPublicKeys.clear()
        sessionSecrets.clear()
        transportCiphers.clear()
        lastRotationTimestampMillis.clear()
        peerIdentityBundles.clear()
    }

    fun clear() {
        // Security: zeroize all sensitive key material before removing references.
        // Prevents old keys/secrets from lingering in heap memory.
        clearSessionState()
        localKeyPair.privateKey.zeroize()
        broadcastKeyPair.privateKey.zeroize()
    }
}

// --- Sealed result types ---

/** Outcome of encrypting a payload for a specific recipient. */
internal sealed interface SealResult {
    /** Encryption succeeded. */
    data class Sealed(val ciphertext: ByteArray) : SealResult {
        // Constant-time: prevents timing side-channel leaks about ciphertext.
        override fun equals(other: Any?): Boolean =
            other is Sealed && ciphertext.constantTimeEquals(other.ciphertext)

        override fun hashCode(): Int = ciphertext.contentHashCode()
    }

    /** No session key exists for the recipient. */
    data object UnknownRecipient : SealResult
}

/** Outcome of decrypting an inbound payload. */
internal sealed interface UnsealResult {
    /** Decryption succeeded. */
    data class Decrypted(val plaintext: ByteArray) : UnsealResult {
        // Constant-time: prevents timing side-channel leaks about plaintext.
        override fun equals(other: Any?): Boolean =
            other is Decrypted && plaintext.constantTimeEquals(other.plaintext)

        override fun hashCode(): Int = plaintext.contentHashCode()
    }

    /** Decryption failed (authentication error). */
    data class Failed(val originalPayload: ByteArray) : UnsealResult {
        // Constant-time: consistent with all other byte-array comparisons in this file.
        override fun equals(other: Any?): Boolean =
            other is Failed && originalPayload.constantTimeEquals(other.originalPayload)

        override fun hashCode(): Int = originalPayload.contentHashCode()
    }

    /** Payload too short to contain a valid ciphertext. */
    data class TooShort(val originalPayload: ByteArray) : UnsealResult {
        // Constant-time: consistent with all other byte-array comparisons in this file.
        override fun equals(other: Any?): Boolean =
            other is TooShort && originalPayload.constantTimeEquals(other.originalPayload)

        override fun hashCode(): Int = originalPayload.contentHashCode()
    }
}

/** A detached Ed25519 signature and the signer's public key. */
internal data class SignedPayload(
    val signature: ByteArray,
    val signerPublicKey: ByteArray,
) {
    // Constant-time: prevents timing side-channel leaks about
    // signature and key material.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SignedPayload) return false
        return signature.constantTimeEquals(other.signature) &&
            signerPublicKey.constantTimeEquals(other.signerPublicKey)
    }

    override fun hashCode(): Int {
        var result = signature.contentHashCode()
        result = 31 * result + signerPublicKey.contentHashCode()
        return result
    }
}

/** Outcome of registering a peer's public key after handshake. */
internal sealed interface KeyRegistrationResult {
    /** First time seeing this peer's key. */
    data object New : KeyRegistrationResult

    /** The peer's key differs from the previously pinned one. */
    data class Changed(val previousKey: ByteArray) : KeyRegistrationResult {
        // Constant-time: prevents timing side-channel leaks about key material.
        override fun equals(other: Any?): Boolean =
            other is Changed && previousKey.constantTimeEquals(other.previousKey)

        override fun hashCode(): Int = previousKey.contentHashCode()
    }

    /** The peer's key matches the already-pinned one. */
    data object Unchanged : KeyRegistrationResult
}

/** Outcome of processing a peer's identity rotation announcement. */
internal sealed interface RotationResult {
    /** Rotation accepted; the [event] should be emitted to consumers. */
    data class Accepted(val event: KeyChangeEvent) : RotationResult

    /** Rotation rejected (invalid signature or trust violation). */
    data object Rejected : RotationResult

    /** Rotation timestamp is not newer than the last accepted one. */
    data object Stale : RotationResult

    /** The rotating peer is not known. */
    data object UnknownPeer : RotationResult
}
