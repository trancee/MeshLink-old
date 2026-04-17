package io.meshlink.crypto

import io.meshlink.util.ByteArrayKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SecurityEngineTest {

    private fun key(s: String) = ByteArrayKey(s.encodeToByteArray())

    private fun createEngine(): SecurityEngine {
        val crypto = PureKotlinCryptoProvider()
        return SecurityEngine(crypto)
    }

    // --- Vertical slice 1: E2E seal + unseal round-trip ---

    @Test
    fun sealAndUnsealRoundTrip() {
        val sender = createEngine()
        val receiver = createEngine()

        sender.registerPeerKey(key("receiver01"), receiver.localPublicKey)
        receiver.registerPeerKey(key("sender0001"), sender.localPublicKey)

        val plaintext = "hello mesh".encodeToByteArray()
        val sealResult = sender.seal(key("receiver01"), plaintext)
        assertIs<SealResult.Sealed>(sealResult)

        val unsealResult = receiver.unseal(sealResult.ciphertext, key("sender0001"))
        assertIs<UnsealResult.Decrypted>(unsealResult)
        assertEquals(plaintext.decodeToString(), unsealResult.plaintext.decodeToString())
    }

    // --- Vertical slice 2: seal for unknown recipient ---

    @Test
    fun sealForUnknownRecipientReturnsUnknownRecipient() {
        val engine = createEngine()
        val result = engine.seal(key("nobody"), "data".encodeToByteArray())
        assertIs<SealResult.UnknownRecipient>(result)
    }

    // --- Vertical slice 3: unseal tampered ciphertext ---

    @Test
    fun unsealTamperedCiphertextReturnsFailed() {
        val sender = createEngine()
        val receiver = createEngine()
        sender.registerPeerKey(key("receiver01"), receiver.localPublicKey)

        val sealed = (sender.seal(key("receiver01"), "secret".encodeToByteArray()) as SealResult.Sealed).ciphertext
        // Tamper with the ciphertext
        sealed[sealed.size - 1] = (sealed[sealed.size - 1] + 1).toByte()

        val result = receiver.unseal(sealed)
        assertIs<UnsealResult.Failed>(result)
    }

    // --- Vertical slice 4: unseal payload too short ---

    @Test
    fun unsealPayloadTooShortReturnsTooShort() {
        val engine = createEngine()
        val short = ByteArray(47) // < 48 minimum
        val result = engine.unseal(short)
        assertIs<UnsealResult.TooShort>(result)
        assertTrue(result.originalPayload.contentEquals(short))
    }

    // --- Vertical slice 5: sign and verify round-trip ---

    @Test
    fun signAndVerifyRoundTrip() {
        val engine = createEngine()
        val data = "important data".encodeToByteArray()
        val signed = engine.sign(data)

        assertTrue(engine.verify(signed.signerPublicKey, data, signed.signature))
    }

    @Test
    fun verifyRejectsTamperedSignature() {
        val engine = createEngine()
        val data = "important data".encodeToByteArray()
        val signed = engine.sign(data)

        val tampered = signed.signature.copyOf()
        tampered[0] = (tampered[0] + 1).toByte()

        assertFalse(engine.verify(signed.signerPublicKey, data, tampered))
    }

    @Test
    fun verifyRejectsTamperedData() {
        val engine = createEngine()
        val data = "important data".encodeToByteArray()
        val signed = engine.sign(data)

        assertFalse(engine.verify(signed.signerPublicKey, "wrong data".encodeToByteArray(), signed.signature))
    }

    // --- Vertical slice 6: identity rotation ---

    @Test
    fun registerNewKeyReturnsNew() {
        val engine = createEngine()
        val peerKey = ByteArray(32) { it.toByte() }
        val result = engine.registerPeerKey(key("peer1"), peerKey)
        assertIs<KeyRegistrationResult.New>(result)
    }

    @Test
    fun registerSameKeyReturnsUnchanged() {
        val engine = createEngine()
        val peerKey = ByteArray(32) { it.toByte() }
        engine.registerPeerKey(key("peer1"), peerKey)
        val result = engine.registerPeerKey(key("peer1"), peerKey)
        assertIs<KeyRegistrationResult.Unchanged>(result)
    }

    @Test
    fun registerDifferentKeyReturnsChanged() {
        val engine = createEngine()
        val key1 = ByteArray(32) { it.toByte() }
        val key2 = ByteArray(32) { (it + 1).toByte() }
        engine.registerPeerKey(key("peer1"), key1)
        val result = engine.registerPeerKey(key("peer1"), key2)
        assertIs<KeyRegistrationResult.Changed>(result)
        assertTrue(result.previousKey.contentEquals(key1))
    }

    @Test
    fun registeredKeyIsRetrievable() {
        val engine = createEngine()
        val peerKey = ByteArray(32) { it.toByte() }
        engine.registerPeerKey(key("peer1"), peerKey)
        assertTrue(engine.peerPublicKey(key("peer1"))!!.contentEquals(peerKey))
    }

    @Test
    fun unknownPeerKeyReturnsNull() {
        val engine = createEngine()
        assertNull(engine.peerPublicKey(key("unknown")))
    }

    // --- Vertical slice 8: identity rotation ---

    @Test
    fun rotateIdentityChangesKeys() {
        val engine = createEngine()
        val oldPub = engine.localPublicKey.copyOf()
        val oldBroadcast = engine.localBroadcastPublicKey.copyOf()

        engine.rotateIdentity()

        assertFalse(engine.localPublicKey.contentEquals(oldPub))
        assertFalse(engine.localBroadcastPublicKey.contentEquals(oldBroadcast))
    }

    @Test
    fun rotateIdentityBreaksOldSealedMessages() {
        val sender = createEngine()
        val receiver = createEngine()
        sender.registerPeerKey(key("receiver01"), receiver.localPublicKey)

        val sealed = (sender.seal(key("receiver01"), "before rotation".encodeToByteArray()) as SealResult.Sealed).ciphertext

        receiver.rotateIdentity() // new key pair

        val result = receiver.unseal(sealed)
        assertIs<UnsealResult.Failed>(result) // can't decrypt with new keys
    }

    // --- Vertical slice 9: clear resets peer keys ---

    @Test
    fun clearResetsPeerKeys() {
        val engine = createEngine()
        val other = createEngine()
        engine.registerPeerKey(key("peer1"), other.localPublicKey)

        // Before clear, seal should work
        assertIs<SealResult.Sealed>(engine.seal(key("peer1"), "test".encodeToByteArray()))

        engine.clear()

        // After clear, peer key is gone
        assertNull(engine.peerPublicKey(key("peer1")))
        assertIs<SealResult.UnknownRecipient>(engine.seal(key("peer1"), "test".encodeToByteArray()))
    }

    // --- TM-007: Rotation timestamp freshness ---

    @Test
    fun rotationAnnouncementWithFreshTimestampAccepted() {
        var now = 100_000L
        val crypto = PureKotlinCryptoProvider()
        val engine = SecurityEngine(crypto, clock = { now }, rotationFreshnessWindowMillis = 30_000L)

        // Generate keys for "peer" and register old key
        val oldKp = crypto.generateX25519KeyPair()
        val newKp = crypto.generateX25519KeyPair()
        val oldEd = crypto.generateEd25519KeyPair()
        val newEd = crypto.generateEd25519KeyPair()
        engine.registerPeerKey(key("0a0b0c0d0e0f0102030405060708090a"), oldKp.publicKey)

        // Build a valid rotation announcement at current time
        val payload = io.meshlink.wire.RotationAnnouncement.buildSignablePayload(
            oldKp.publicKey, newKp.publicKey, oldEd.publicKey, newEd.publicKey, now.toULong(),
        )
        val sig = crypto.sign(oldEd.privateKey, payload)

        val msg = io.meshlink.wire.RotationAnnouncement.RotationMessage(
            oldKp.publicKey, newKp.publicKey, oldEd.publicKey, newEd.publicKey, now.toULong(), sig,
        )

        val result = engine.handleRotationAnnouncement(key("0a0b0c0d0e0f0102030405060708090a"), msg)
        assertIs<RotationResult.Accepted>(result)
    }

    @Test
    fun rotationAnnouncementWithExpiredTimestampRejectedAsStale() {
        var now = 100_000L
        val crypto = PureKotlinCryptoProvider()
        val engine = SecurityEngine(crypto, clock = { now }, rotationFreshnessWindowMillis = 30_000L)

        val oldKp = crypto.generateX25519KeyPair()
        val newKp = crypto.generateX25519KeyPair()
        val oldEd = crypto.generateEd25519KeyPair()
        val newEd = crypto.generateEd25519KeyPair()
        engine.registerPeerKey(key("0a0b0c0d0e0f0102030405060708090a"), oldKp.publicKey)

        // Announcement timestamp is 60s in the past (outside 30s window)
        val staleTs = (now - 60_000L).toULong()
        val payload = io.meshlink.wire.RotationAnnouncement.buildSignablePayload(
            oldKp.publicKey, newKp.publicKey, oldEd.publicKey, newEd.publicKey, staleTs,
        )
        val sig = crypto.sign(oldEd.privateKey, payload)

        val msg = io.meshlink.wire.RotationAnnouncement.RotationMessage(
            oldKp.publicKey, newKp.publicKey, oldEd.publicKey, newEd.publicKey, staleTs, sig,
        )

        val result = engine.handleRotationAnnouncement(key("0a0b0c0d0e0f0102030405060708090a"), msg)
        assertIs<RotationResult.Stale>(result)
    }

    @Test
    fun rotationReplayWithSameTimestampRejectedAsStale() {
        var now = 100_000L
        val crypto = PureKotlinCryptoProvider()
        val engine = SecurityEngine(crypto, clock = { now }, rotationFreshnessWindowMillis = 30_000L)

        val oldKp = crypto.generateX25519KeyPair()
        val newKp = crypto.generateX25519KeyPair()
        val oldEd = crypto.generateEd25519KeyPair()
        val newEd = crypto.generateEd25519KeyPair()
        engine.registerPeerKey(key("0a0b0c0d0e0f0102030405060708090a"), oldKp.publicKey)

        val payload = io.meshlink.wire.RotationAnnouncement.buildSignablePayload(
            oldKp.publicKey, newKp.publicKey, oldEd.publicKey, newEd.publicKey, now.toULong(),
        )
        val sig = crypto.sign(oldEd.privateKey, payload)
        val msg = io.meshlink.wire.RotationAnnouncement.RotationMessage(
            oldKp.publicKey, newKp.publicKey, oldEd.publicKey, newEd.publicKey, now.toULong(), sig,
        )

        // First rotation accepted
        assertIs<RotationResult.Accepted>(engine.handleRotationAnnouncement(key("0a0b0c0d0e0f0102030405060708090a"), msg))

        // Build a second rotation from newKp -> newerKp with the SAME timestamp
        val newerKp = crypto.generateX25519KeyPair()
        val newerEd = crypto.generateEd25519KeyPair()
        val payload2 = io.meshlink.wire.RotationAnnouncement.buildSignablePayload(
            newKp.publicKey, newerKp.publicKey, newEd.publicKey, newerEd.publicKey, now.toULong(),
        )
        val sig2 = crypto.sign(newEd.privateKey, payload2)
        val msg2 = io.meshlink.wire.RotationAnnouncement.RotationMessage(
            newKp.publicKey, newerKp.publicKey, newEd.publicKey, newerEd.publicKey, now.toULong(), sig2,
        )

        // Same timestamp → rejected as stale
        val result = engine.handleRotationAnnouncement(key("0a0b0c0d0e0f0102030405060708090a"), msg2)
        assertIs<RotationResult.Stale>(result)
    }

    // --- Vertical slice 9: unseal falls back to pure Noise K when no session secret ---

    @Test
    fun unsealFallsBackToNoiseKWithoutSessionSecret() {
        val sender = createEngine()
        val receiver = createEngine()

        // Register peer key directly (no handshake → no session secret)
        sender.registerPeerKey(key("receiver01"), receiver.localPublicKey)
        receiver.registerPeerKey(key("sender0001"), sender.localPublicKey)

        val plaintext = "no-session message".encodeToByteArray()
        val sealResult = sender.seal(key("receiver01"), plaintext)
        assertIs<SealResult.Sealed>(sealResult)

        // Receiver has no session secret for this peer — should still decrypt via DH(s,rs)
        val unsealResult = receiver.unseal(sealResult.ciphertext, key("sender0001"))
        assertIs<UnsealResult.Decrypted>(unsealResult)
        assertEquals(plaintext.decodeToString(), unsealResult.plaintext.decodeToString())
    }

    // --- Vertical slice 10: clear erases session secrets ---

    @Test
    fun clearErasesSessionSecrets() {
        val engine = createEngine()
        engine.registerPeerKey(key("peer01"), CryptoProvider().generateX25519KeyPair().publicKey)

        engine.clear()

        // After clear, no peer keys or session secrets remain
        assertNull(engine.peerPublicKey(key("peer01")))
    }

    // --- Duplicate identity detection ---

    @Test
    fun duplicatePublicKeyEmitsDiagnostic() {
        val crypto = PureKotlinCryptoProvider()
        val sink = io.meshlink.diagnostics.DiagnosticSink(enabled = true)
        val engine = SecurityEngine(crypto, diagnosticSink = sink)

        // Register two different peer IDs with the SAME public key
        val sharedKey = crypto.generateX25519KeyPair().publicKey
        engine.registerPeerKey(key("peer-aaa"), sharedKey)
        engine.registerPeerKey(key("peer-bbb"), sharedKey)

        // Collect diagnostic events emitted
        val events = mutableListOf<io.meshlink.diagnostics.DiagnosticEvent>()
        @Suppress("DEPRECATION")
        sink.drainTo(events)

        val duplicateEvents = events.filter {
            it.code == io.meshlink.diagnostics.DiagnosticCode.DUPLICATE_IDENTITY
        }
        assertTrue(
            duplicateEvents.isNotEmpty(),
            "Should emit DUPLICATE_IDENTITY diagnostic when same key registered for two peers",
        )
    }

    // --- FIND-01: rotateIdentity must NOT zeroize new private keys ---

    @Test
    fun rotateIdentityDoesNotZeroizeNewPrivateKeys() {
        val crypto = PureKotlinCryptoProvider()
        val engine = SecurityEngine(crypto)

        val oldPublicKey = engine.localPublicKey.copyOf()
        val rotation = engine.rotateIdentity()

        // After rotation, the engine must hold NEW keys that are NOT zeroed.
        // Verify by sealing a message with the new identity — this will fail
        // if the new private key was zeroized (FIND-01 regression).
        val receiver = SecurityEngine(crypto)
        receiver.registerPeerKey(key("sender0001"), engine.localPublicKey)
        engine.registerPeerKey(key("receiver01"), receiver.localPublicKey)

        val plaintext = "post-rotation message".encodeToByteArray()
        val sealed = engine.seal(key("receiver01"), plaintext)
        assertIs<SealResult.Sealed>(sealed, "Sealing after rotation must succeed (new key not zeroed)")

        val unsealed = receiver.unseal(sealed.ciphertext, key("sender0001"))
        assertIs<UnsealResult.Decrypted>(unsealed, "Unsealing after rotation must succeed")
        assertEquals(
            plaintext.decodeToString(),
            unsealed.plaintext.decodeToString(),
            "Round-trip after rotation must preserve plaintext",
        )

        // Verify old keys are different from new keys (rotation actually happened)
        assertFalse(
            oldPublicKey.contentEquals(engine.localPublicKey),
            "Public key must change after rotation",
        )
    }

    @Test
    fun clearSessionStateDoesNotAffectIdentityKeys() {
        val engine = createEngine()
        val pubKeyBefore = engine.localPublicKey.copyOf()

        // Register a peer, then clear session state
        engine.registerPeerKey(key("peer01"), ByteArray(32) { 0x42 })
        engine.clearSessionState()

        // Identity keys must survive clearSessionState()
        assertTrue(
            pubKeyBefore.contentEquals(engine.localPublicKey),
            "clearSessionState must not change identity keys",
        )

        // But peer state must be cleared
        assertNull(engine.peerPublicKey(key("peer01")), "Peer keys must be cleared")
    }
}
