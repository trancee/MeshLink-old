package io.meshlink.crypto

import io.meshlink.diagnostics.DiagnosticCode
import io.meshlink.diagnostics.DiagnosticEvent
import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.toKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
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
        @Suppress("DEPRECATION_ERROR")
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

    // --- Transport cipher lifecycle ---

    @Test
    fun transportEncryptDecryptRoundTrip() {
        val crypto = PureKotlinCryptoProvider()
        val aliceEngine = SecurityEngine(crypto, localPeerId = ByteArray(12) { 0xAA.toByte() })
        val bobEngine = SecurityEngine(crypto, localPeerId = ByteArray(12) { 0xBB.toByte() })

        val aliceId = ByteArray(12) { 0xAA.toByte() }
        val bobId = ByteArray(12) { 0xBB.toByte() }

        assertFalse(aliceEngine.hasTransportCipher(bobId), "No cipher before handshake")
        assertFalse(aliceEngine.isHandshakeComplete(bobId), "Handshake not complete yet")

        // Complete a full Noise XX handshake using SecurityEngine's handshake API
        val msg1 = aliceEngine.initiateHandshake(bobId)
        assertNotNull(msg1)

        val msg2 = bobEngine.handleHandshakeMessage(aliceId, msg1)
        assertNotNull(msg2, "Responder returns msg2 (handleHandshakeMessage response path)")

        val msg3 = aliceEngine.handleHandshakeMessage(bobId, msg2)
        assertNotNull(msg3, "Initiator returns msg3")

        val msg4 = bobEngine.handleHandshakeMessage(aliceId, msg3)
        assertNull(msg4, "No more messages after msg3")

        assertTrue(aliceEngine.hasTransportCipher(bobId), "Transport cipher installed after handshake")
        assertTrue(aliceEngine.isHandshakeComplete(bobId), "Handshake complete")
        assertTrue(bobEngine.hasTransportCipher(aliceId), "Bob has transport cipher too")

        val frame = "hop-by-hop frame".encodeToByteArray()
        val encrypted = aliceEngine.transportEncrypt(bobId, frame)
        assertNotNull(encrypted)

        val decrypted = bobEngine.transportDecrypt(aliceId, encrypted)
        assertNotNull(decrypted)
        assertEquals(frame.decodeToString(), decrypted.decodeToString())
    }

    @Test
    fun transportDecryptTamperedFrameReturnsNull() {
        val crypto = PureKotlinCryptoProvider()
        val aliceEngine = SecurityEngine(crypto, localPeerId = ByteArray(12) { 0xAA.toByte() })
        val bobEngine = SecurityEngine(crypto, localPeerId = ByteArray(12) { 0xBB.toByte() })

        val aliceId = ByteArray(12) { 0xAA.toByte() }
        val bobId = ByteArray(12) { 0xBB.toByte() }

        val msg1 = aliceEngine.initiateHandshake(bobId)!!
        val msg2 = bobEngine.handleHandshakeMessage(aliceId, msg1)!!
        val msg3 = aliceEngine.handleHandshakeMessage(bobId, msg2)!!
        bobEngine.handleHandshakeMessage(aliceId, msg3)

        val frame = "sensitive".encodeToByteArray()
        val encrypted = aliceEngine.transportEncrypt(bobId, frame)!!

        // Tamper with the ciphertext
        encrypted[encrypted.size - 1] = (encrypted[encrypted.size - 1] + 1).toByte()
        val result = bobEngine.transportDecrypt(aliceId, encrypted)
        assertNull(result, "Tampered frame must fail decryption")
    }

    @Test
    fun transportEncryptReturnsNullWithoutHandshake() {
        val engine = createEngine()
        val peerId = ByteArray(12) { 0x01 }
        assertFalse(engine.hasTransportCipher(peerId))
        assertNull(engine.transportEncrypt(peerId, "frame".encodeToByteArray()))
        assertNull(engine.transportDecrypt(peerId, "frame".encodeToByteArray()))
    }

    // --- Unseal: session secret mismatch falls back to sender-key-only path ---

    @Test
    fun unsealWithStaleSessionSecretFallsThroughToFailed() {
        // Scenario: receiver has a session secret stored but the message was sealed
        // by a sender that had a DIFFERENT (stale) session secret — e.g. the sender
        // re-registered their key without re-doing the handshake. In this case:
        // 1. senderKey != null, sessionSecret != null
        // 2. Decrypt with sessionSecret throws (wrong secret)
        // 3. Fall through to sender-key-only attempt
        // 4. Also fails (message was sealed with session secret mixed in)
        // 5. Returns UnsealResult.Failed
        val crypto = PureKotlinCryptoProvider()

        val aliceId = ByteArray(12) { 0xAA.toByte() }
        val bobId = ByteArray(12) { 0xBB.toByte() }

        // Complete first handshake: both sides get session secrets
        val aliceEngine = SecurityEngine(crypto, localPeerId = aliceId)
        val bobEngine = SecurityEngine(crypto, localPeerId = bobId)

        val h1 = aliceEngine.initiateHandshake(bobId)!!
        val h2 = bobEngine.handleHandshakeMessage(aliceId, h1)!!
        val h3 = aliceEngine.handleHandshakeMessage(bobId, h2)!!
        bobEngine.handleHandshakeMessage(aliceId, h3)

        // Alice seals a message to Bob using session secret from first handshake
        val plaintext = "session-sealed".encodeToByteArray()
        val sealed = aliceEngine.seal(ByteArrayKey(bobId), plaintext) as SealResult.Sealed

        // Now create a fresh Bob engine with a DIFFERENT session secret for Alice.
        // We do this by completing a new handshake with a NEW Alice engine (different
        // static key) — this gives Bob a different session secret under aliceId.
        val aliceEngine2 = SecurityEngine(crypto, localPeerId = aliceId)
        val bobEngine2 = SecurityEngine(crypto, localPeerId = bobId)

        val n1 = aliceEngine2.initiateHandshake(bobId)!!
        val n2 = bobEngine2.handleHandshakeMessage(aliceId, n1)!!
        val n3 = aliceEngine2.handleHandshakeMessage(bobId, n2)!!
        bobEngine2.handleHandshakeMessage(aliceId, n3)

        // bobEngine2 has a session secret for aliceId derived from aliceEngine2 (not aliceEngine).
        // It also knows aliceEngine2's public key, not aliceEngine's.
        // Register aliceEngine's (original) public key under aliceId so senderKey != null.
        // This exercises: senderKey != null, sessionSecret != null (from handshake with aliceEngine2),
        // but the ciphertext was sealed by aliceEngine (different session secret) → fallthrough.
        // Note: we need to overwrite the registered key to be aliceEngine's key.
        bobEngine2.registerPeerKey(ByteArrayKey(aliceId), aliceEngine.localPublicKey)

        // Now unseal: bobEngine2 has senderKey=aliceEngine.localPublicKey AND a session
        // secret from aliceEngine2's handshake. The ciphertext was sealed by aliceEngine.
        // Step 1: session secret mismatch → throws (line 81 fallthrough)
        // Step 2: sender-key-only → fails (message had session secret baked in)
        // Result: UnsealResult.Failed
        val result = bobEngine2.unseal(sealed.ciphertext, ByteArrayKey(aliceId))
        assertIs<UnsealResult.Failed>(result, "Should fail: session secret mismatch and key-only also fails")
    }

    // --- Duplicate identity via handshake registration path ---

    @Test
    fun duplicateKeyViaHandshakeRegistrationEmitsDiagnostic() {
        val crypto = PureKotlinCryptoProvider()
        val sink = DiagnosticSink(enabled = true)
        val engineA = SecurityEngine(crypto, diagnosticSink = sink)
        val engineB = SecurityEngine(crypto, diagnosticSink = sink)

        // Register engineA's public key under peer-x directly (without handshake)
        engineB.registerPeerKey(
            key("peer-x-000000000000"),
            engineA.localPublicKey,
        )

        // Now complete a handshake between engineA and engineB.
        // When registerCompletedHandshakeKey fires for the handshake-derived key,
        // it will see engineA's static key is already registered under a different peer ID.
        val peerA = ByteArray(12) { 0xAA.toByte() }
        val peerB = ByteArray(12) { 0xBB.toByte() }
        val msg1 = engineA.initiateHandshake(peerB)!!
        val msg2 = engineB.handleHandshakeMessage(peerA, msg1)
        assertNotNull(msg2)
        val msg3 = engineA.handleHandshakeMessage(peerB, msg2)
        assertNotNull(msg3)
        engineB.handleHandshakeMessage(peerA, msg3)

        val events = mutableListOf<DiagnosticEvent>()
        @Suppress("DEPRECATION_ERROR")
        sink.drainTo(events)
        val duplicates = events.filter { it.code == DiagnosticCode.DUPLICATE_IDENTITY }
        assertTrue(
            duplicates.isNotEmpty(),
            "DUPLICATE_IDENTITY should be emitted when handshake reveals key already registered for a different peer",
        )
    }

    // --- clearSessionState destroys transport ciphers ---

    @Test
    fun clearSessionStateDestroysTransportCiphers() {
        val crypto = PureKotlinCryptoProvider()
        val aliceEngine = SecurityEngine(crypto, localPeerId = ByteArray(12) { 0xAA.toByte() })
        val bobEngine = SecurityEngine(crypto, localPeerId = ByteArray(12) { 0xBB.toByte() })

        val aliceId = ByteArray(12) { 0xAA.toByte() }
        val bobId = ByteArray(12) { 0xBB.toByte() }

        // Complete handshake to install transport ciphers and session secrets
        val msg1 = aliceEngine.initiateHandshake(bobId)!!
        val msg2 = bobEngine.handleHandshakeMessage(aliceId, msg1)!!
        val msg3 = aliceEngine.handleHandshakeMessage(bobId, msg2)!!
        bobEngine.handleHandshakeMessage(aliceId, msg3)

        assertTrue(aliceEngine.hasTransportCipher(bobId))
        assertTrue(aliceEngine.isHandshakeComplete(bobId))

        // clearSessionState must destroy transport ciphers and clear peer keys
        aliceEngine.clearSessionState()

        assertFalse(aliceEngine.hasTransportCipher(bobId), "Transport cipher must be gone after clearSessionState")
        assertNull(aliceEngine.peerPublicKey(ByteArrayKey(bobId)), "Peer public key must be cleared")
        assertFalse(aliceEngine.isHandshakeComplete(bobId), "Handshake must no longer be complete")
    }

    // --- peerHandshakePayload returns non-null after handshake ---

    @Test
    fun peerHandshakePayloadIsNonNullAfterHandshake() {
        val crypto = PureKotlinCryptoProvider()
        // Must provide a payload >= HandshakePayload.SIZE (5 bytes) to get non-null result
        val payload = ByteArray(5) { it.toByte() }
        val aliceEngine = SecurityEngine(crypto, localPeerId = ByteArray(12) { 0xAA.toByte() }, handshakePayload = payload)
        val bobEngine = SecurityEngine(crypto, localPeerId = ByteArray(12) { 0xBB.toByte() }, handshakePayload = payload)

        val aliceId = ByteArray(12) { 0xAA.toByte() }
        val bobId = ByteArray(12) { 0xBB.toByte() }

        val msg1 = aliceEngine.initiateHandshake(bobId)!!
        val msg2 = bobEngine.handleHandshakeMessage(aliceId, msg1)!!
        val msg3 = aliceEngine.handleHandshakeMessage(bobId, msg2)!!
        bobEngine.handleHandshakeMessage(aliceId, msg3)

        assertNotNull(
            aliceEngine.peerHandshakePayload(bobId),
            "peerHandshakePayload should be non-null after completed handshake with payload",
        )
    }

    @Test
    fun peerHandshakePayloadIsNullBeforeHandshake() {
        val engine = createEngine()
        assertNull(
            engine.peerHandshakePayload(ByteArray(12) { 0x01 }),
            "peerHandshakePayload must be null before any handshake",
        )
    }

    // --- IdentityRotation.equals() and hashCode() ---

    @Test
    fun identityRotationEqualsAndHashCode() {
        val engine = createEngine()

        val rotation1 = engine.rotateIdentity()
        // Same object: reflexive equality
        assertEquals(rotation1, rotation1)
        assertEquals(rotation1.hashCode(), rotation1.hashCode())

        // Build a structurally identical copy by copying all fields
        val copy = SecurityEngine.IdentityRotation(
            oldX25519PublicKey = rotation1.oldX25519PublicKey.copyOf(),
            newX25519PublicKey = rotation1.newX25519PublicKey.copyOf(),
            oldEd25519PublicKey = rotation1.oldEd25519PublicKey.copyOf(),
            newEd25519PublicKey = rotation1.newEd25519PublicKey.copyOf(),
            oldEd25519PrivateKey = rotation1.oldEd25519PrivateKey.copyOf(),
        )
        assertEquals(rotation1, copy, "IdentityRotation with identical content must be equal")
        assertEquals(rotation1.hashCode(), copy.hashCode(), "Equal objects must have same hashCode")

        // A second rotation produces completely different key material
        val rotation2 = engine.rotateIdentity()
        assertFalse(
            rotation1 == rotation2,
            "Two distinct rotations must not be equal",
        )
    }

    // --- clearPeer removes transport cipher, session secret, and peer key ---

    @Test
    fun clearPeerRemovesAllSessionDataForThatPeer() {
        val crypto = PureKotlinCryptoProvider()
        val aliceEngine = SecurityEngine(crypto, localPeerId = ByteArray(12) { 0xAA.toByte() })
        val bobEngine = SecurityEngine(crypto, localPeerId = ByteArray(12) { 0xBB.toByte() })

        val aliceId = ByteArray(12) { 0xAA.toByte() }
        val bobId = ByteArray(12) { 0xBB.toByte() }

        // Complete handshake: installs transport cipher, session secret, and peer public key
        val msg1 = aliceEngine.initiateHandshake(bobId)!!
        val msg2 = bobEngine.handleHandshakeMessage(aliceId, msg1)!!
        val msg3 = aliceEngine.handleHandshakeMessage(bobId, msg2)!!
        bobEngine.handleHandshakeMessage(aliceId, msg3)

        assertTrue(aliceEngine.hasTransportCipher(bobId), "Transport cipher installed before clearPeer")
        assertNotNull(aliceEngine.peerPublicKey(ByteArrayKey(bobId)), "Peer key known before clearPeer")
        assertTrue(aliceEngine.isHandshakeComplete(bobId), "Handshake complete before clearPeer")

        aliceEngine.clearPeer(bobId)

        assertFalse(aliceEngine.hasTransportCipher(bobId), "Transport cipher must be gone after clearPeer")
        assertNull(aliceEngine.peerPublicKey(ByteArrayKey(bobId)), "Peer key must be null after clearPeer")
        assertFalse(aliceEngine.isHandshakeComplete(bobId), "Handshake must no longer be complete after clearPeer")
    }

    @Test
    fun clearPeerClearSocketsSessionStateDoesNotAffectIdentityKeys() {
        val crypto = PureKotlinCryptoProvider()
        val aliceEngine = SecurityEngine(crypto, localPeerId = ByteArray(12) { 0xAA.toByte() })
        val bobEngine = SecurityEngine(crypto, localPeerId = ByteArray(12) { 0xBB.toByte() })

        val aliceId = ByteArray(12) { 0xAA.toByte() }
        val bobId = ByteArray(12) { 0xBB.toByte() }

        val publicKeyBefore = aliceEngine.localPublicKey.copyOf()

        val msg1 = aliceEngine.initiateHandshake(bobId)!!
        val msg2 = bobEngine.handleHandshakeMessage(aliceId, msg1)!!
        val msg3 = aliceEngine.handleHandshakeMessage(bobId, msg2)!!
        bobEngine.handleHandshakeMessage(aliceId, msg3)

        aliceEngine.clearPeer(bobId)

        assertTrue(
            publicKeyBefore.contentEquals(aliceEngine.localPublicKey),
            "clearPeer must not affect alice's own identity key",
        )
    }

    @Test
    fun clearPeerDoesNotAffectOtherPeers() {
        val crypto = PureKotlinCryptoProvider()
        val aliceEngine = SecurityEngine(crypto, localPeerId = ByteArray(12) { 0xAA.toByte() })
        val bobEngine = SecurityEngine(crypto, localPeerId = ByteArray(12) { 0xBB.toByte() })
        val carolEngine = SecurityEngine(crypto, localPeerId = ByteArray(12) { 0xCC.toByte() })

        val aliceId = ByteArray(12) { 0xAA.toByte() }
        val bobId = ByteArray(12) { 0xBB.toByte() }
        val carolId = ByteArray(12) { 0xCC.toByte() }

        // Alice handshakes with Bob
        run {
            val m1 = aliceEngine.initiateHandshake(bobId)!!
            val m2 = bobEngine.handleHandshakeMessage(aliceId, m1)!!
            val m3 = aliceEngine.handleHandshakeMessage(bobId, m2)!!
            bobEngine.handleHandshakeMessage(aliceId, m3)
        }
        // Alice handshakes with Carol
        run {
            val m1 = aliceEngine.initiateHandshake(carolId)!!
            val m2 = carolEngine.handleHandshakeMessage(aliceId, m1)!!
            val m3 = aliceEngine.handleHandshakeMessage(carolId, m2)!!
            carolEngine.handleHandshakeMessage(aliceId, m3)
        }

        assertTrue(aliceEngine.hasTransportCipher(carolId), "Carol cipher present before clearing Bob")
        aliceEngine.clearPeer(bobId)

        assertFalse(aliceEngine.hasTransportCipher(bobId), "Bob's cipher removed")
        assertTrue(aliceEngine.hasTransportCipher(carolId), "Carol's cipher unaffected by Bob clearPeer")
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

    // --- IdentityRotation equality ---

    @Test
    fun identityRotationEqualsItself() {
        val crypto = PureKotlinCryptoProvider()
        val engine = SecurityEngine(crypto)
        val rotation = engine.rotateIdentity()
        assertEquals(rotation, rotation, "IdentityRotation must equal itself")
    }

    @Test
    fun identityRotationNotEqualToDifferentRotation() {
        val crypto = PureKotlinCryptoProvider()
        val engine = SecurityEngine(crypto)
        val r1 = engine.rotateIdentity()
        val r2 = engine.rotateIdentity()
        assertFalse(r1 == r2, "Two different rotations should not be equal")
        // Also verify hashCode is deterministic
        assertEquals(r1.hashCode(), r1.hashCode())
    }

    // --- clearPeer with session data ---

    @Test
    fun clearPeerRemovesTransportCipherAndSessionKeys() {
        val crypto = PureKotlinCryptoProvider()
        val aliceEngine = SecurityEngine(crypto, localPeerId = ByteArray(12) { 0xAA.toByte() })
        val bobEngine = SecurityEngine(crypto, localPeerId = ByteArray(12) { 0xBB.toByte() })
        val aliceId = ByteArray(12) { 0xAA.toByte() }
        val bobId = ByteArray(12) { 0xBB.toByte() }

        // Complete handshake to install transport cipher + session keys
        val msg1 = aliceEngine.initiateHandshake(bobId)!!
        val msg2 = bobEngine.handleHandshakeMessage(aliceId, msg1)!!
        aliceEngine.handleHandshakeMessage(bobId, msg2)

        // Verify session is established
        assertTrue(aliceEngine.hasTransportCipher(bobId))
        assertNotNull(aliceEngine.peerPublicKey(bobId.toKey()))

        // Clear peer
        aliceEngine.clearPeer(bobId)

        // Verify all session data removed
        assertFalse(aliceEngine.hasTransportCipher(bobId))
        assertNull(aliceEngine.peerPublicKey(bobId.toKey()))
        assertFalse(aliceEngine.isHandshakeComplete(bobId))
    }

    // --- peerHandshakePayload ---

    @Test
    fun peerHandshakePayloadReturnsNullBeforeHandshake() {
        val crypto = PureKotlinCryptoProvider()
        val engine = SecurityEngine(crypto)
        assertNull(engine.peerHandshakePayload(ByteArray(12) { 0xFF.toByte() }))
    }
}
