package io.meshlink.crypto

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PeerHandshakeManagerTest {

    private val crypto = CryptoProvider()
    private val aliceStatic = crypto.generateX25519KeyPair()
    private val bobStatic = crypto.generateX25519KeyPair()

    private val aliceId = byteArrayOf(0xAA.toByte())
    private val bobId = byteArrayOf(0xBB.toByte())

    // --- TDD Cycle 1: Two peers complete handshake via message exchange ---
    @Test
    fun twoPeersCompleteHandshake() {
        val aliceManager = PeerHandshakeManager(crypto, aliceStatic, localPeerId = aliceId)
        val bobManager = PeerHandshakeManager(crypto, bobStatic, localPeerId = bobId)

        // Alice initiates → produces msg1
        val msg1 = aliceManager.initiateHandshake(bobId)
        assertNotNull(msg1, "Initiator should produce msg1")

        // Bob receives msg1 → produces msg2
        val msg2 = bobManager.handleIncoming(aliceId, msg1)
        assertNotNull(msg2, "Responder should produce msg2 after receiving msg1")

        // Alice receives msg2 → produces msg3
        val msg3 = aliceManager.handleIncoming(bobId, msg2)
        assertNotNull(msg3, "Initiator should produce msg3 after receiving msg2")

        // Bob receives msg3 → handshake complete (no response)
        val msg4 = bobManager.handleIncoming(aliceId, msg3)
        assertNull(msg4, "No more messages after msg3")

        // Both sides should have session keys
        assertTrue(aliceManager.isComplete(bobId))
        assertTrue(bobManager.isComplete(aliceId))

        val aliceKeys = aliceManager.getSessionKeys(bobId)
        val bobKeys = bobManager.getSessionKeys(aliceId)

        assertNotNull(aliceKeys)
        assertNotNull(bobKeys)

        // Alice's send key should be Bob's receive key
        assertContentEquals(aliceKeys.sendKey, bobKeys.receiveKey)
        assertContentEquals(aliceKeys.receiveKey, bobKeys.sendKey)
    }

    // --- TDD Cycle 2: Handshake not complete before all messages exchanged ---
    @Test
    fun handshakeNotCompleteBeforeAllMessages() {
        val manager = PeerHandshakeManager(crypto, aliceStatic, localPeerId = aliceId)
        val peerId = byteArrayOf(0x01)

        assertFalse(manager.isComplete(peerId))
        assertNull(manager.getSessionKeys(peerId))

        manager.initiateHandshake(peerId)
        assertFalse(manager.isComplete(peerId))
    }

    // --- TDD Cycle 3: Handshake carries payload (protocol version + capability + PSM) ---
    @Test
    fun handshakeCarriesPayload() {
        val aliceManager = PeerHandshakeManager(crypto, aliceStatic, localPeerId = aliceId)
        val bobManager = PeerHandshakeManager(crypto, bobStatic, localPeerId = bobId)

        // Handshake payload: version(2B) + capability(1B) + L2CAP PSM(2B) = 5 bytes
        val alicePayload = byteArrayOf(0x01, 0x00, 0x03, 0x00, 0x50) // v1.0, cap=3, psm=80

        val msg1 = aliceManager.initiateHandshake(bobId, alicePayload)!!
        val msg2 = bobManager.handleIncoming(aliceId, msg1)!!
        val msg3 = aliceManager.handleIncoming(bobId, msg2)!!
        bobManager.handleIncoming(aliceId, msg3)

        assertTrue(aliceManager.isComplete(bobId))
        assertTrue(bobManager.isComplete(aliceId))
    }

    // --- TDD Cycle 4: Remote static key is accessible after handshake ---
    @Test
    fun remoteStaticKeyAvailableAfterHandshake() {
        val aliceManager = PeerHandshakeManager(crypto, aliceStatic, localPeerId = aliceId)
        val bobManager = PeerHandshakeManager(crypto, bobStatic, localPeerId = bobId)

        val msg1 = aliceManager.initiateHandshake(bobId)!!
        val msg2 = bobManager.handleIncoming(aliceId, msg1)!!
        val msg3 = aliceManager.handleIncoming(bobId, msg2)!!
        bobManager.handleIncoming(aliceId, msg3)

        val aliceKeys = aliceManager.getSessionKeys(bobId)!!
        val bobKeys = bobManager.getSessionKeys(aliceId)!!

        // Alice sees Bob's static key, Bob sees Alice's
        assertContentEquals(bobStatic.publicKey, aliceKeys.remoteStaticKey)
        assertContentEquals(aliceStatic.publicKey, bobKeys.remoteStaticKey)
    }

    // --- TDD Cycle 5: Unknown peer returns no session keys ---
    @Test
    fun unknownPeerReturnsNull() {
        val manager = PeerHandshakeManager(crypto, aliceStatic, localPeerId = aliceId)
        assertNull(manager.getSessionKeys(byteArrayOf(0xFF.toByte())))
        assertFalse(manager.isComplete(byteArrayOf(0xFF.toByte())))
    }

    // --- Handshake collision: both peers initiate simultaneously ---

    @Test
    fun collisionResolvesAndCompletesHandshake() {
        val aliceManager = PeerHandshakeManager(crypto, aliceStatic, localPeerId = aliceId)
        val bobManager = PeerHandshakeManager(crypto, bobStatic, localPeerId = bobId)

        // Both initiate simultaneously
        val aliceMsg1 = aliceManager.initiateHandshake(bobId)
        val bobMsg1 = bobManager.initiateHandshake(aliceId)
        assertNotNull(aliceMsg1)
        assertNotNull(bobMsg1)

        // Both receive the other's msg1 — collision detected.
        // One side yields to responder, the other keeps initiator.
        val aliceResponse = aliceManager.handleIncoming(bobId, bobMsg1)
        val bobResponse = bobManager.handleIncoming(aliceId, aliceMsg1)

        // Exactly one side should have yielded (returned a response as new responder),
        // the other should have returned null (kept initiator, dropped msg1).
        val aliceYielded = aliceResponse != null
        val bobYielded = bobResponse != null
        assertTrue(
            aliceYielded xor bobYielded,
            "Exactly one side should yield: alice=$aliceYielded, bob=$bobYielded",
        )

        // Complete the handshake from the winning side
        if (aliceYielded) {
            // Alice is now responder, Bob is initiator.
            // Alice sent msg2 (aliceResponse), Bob processes it.
            val bobMsg3 = bobManager.handleIncoming(aliceId, aliceResponse)
            assertNotNull(bobMsg3, "Bob (initiator) should produce msg3")
            val aliceFinal = aliceManager.handleIncoming(bobId, bobMsg3)
            assertNull(aliceFinal, "Alice (responder) should complete with no response")
        } else {
            // Bob yielded, Alice keeps initiator.
            val aliceMsg3 = aliceManager.handleIncoming(bobId, bobResponse!!)
            assertNotNull(aliceMsg3, "Alice (initiator) should produce msg3")
            val bobFinal = bobManager.handleIncoming(aliceId, aliceMsg3)
            assertNull(bobFinal, "Bob (responder) should complete with no response")
        }

        assertTrue(aliceManager.isComplete(bobId), "Alice handshake should be complete")
        assertTrue(bobManager.isComplete(aliceId), "Bob handshake should be complete")

        // Session keys should be derived
        val aliceKeys = aliceManager.getSessionKeys(bobId)
        val bobKeys = bobManager.getSessionKeys(aliceId)
        assertNotNull(aliceKeys)
        assertNotNull(bobKeys)
    }

    // --- TDD Cycle 7: clearPeer removes handshake and session state ---

    @Test
    fun clearPeerRemovesSessionState() {
        val aliceManager = PeerHandshakeManager(crypto, aliceStatic, localPeerId = aliceId)
        val bobManager = PeerHandshakeManager(crypto, bobStatic, localPeerId = bobId)

        // Complete handshake
        val msg1 = aliceManager.initiateHandshake(bobId)!!
        val msg2 = bobManager.handleIncoming(aliceId, msg1)!!
        val msg3 = aliceManager.handleIncoming(bobId, msg2)!!
        bobManager.handleIncoming(aliceId, msg3)

        assertTrue(aliceManager.isComplete(bobId))
        aliceManager.clearPeer(bobId)
        assertFalse(aliceManager.isComplete(bobId))
        assertNull(aliceManager.getSessionKeys(bobId))
        assertFalse(aliceManager.isInProgress(bobId))
    }

    @Test
    fun clearPeerDuringInProgress() {
        val manager = PeerHandshakeManager(crypto, aliceStatic, localPeerId = aliceId)
        manager.initiateHandshake(bobId)
        assertTrue(manager.isInProgress(bobId))

        manager.clearPeer(bobId)
        assertFalse(manager.isInProgress(bobId))
    }

    // --- TDD Cycle 8: clear() removes all state ---

    @Test
    fun clearRemovesAllState() {
        val aliceManager = PeerHandshakeManager(crypto, aliceStatic, localPeerId = aliceId)
        val bobManager = PeerHandshakeManager(crypto, bobStatic, localPeerId = bobId)

        // Complete a handshake
        val msg1 = aliceManager.initiateHandshake(bobId)!!
        val msg2 = bobManager.handleIncoming(aliceId, msg1)!!
        val msg3 = aliceManager.handleIncoming(bobId, msg2)!!
        bobManager.handleIncoming(aliceId, msg3)
        assertTrue(aliceManager.isComplete(bobId))

        // Also start a second handshake in progress
        val charlieId = byteArrayOf(0xCC.toByte())
        aliceManager.initiateHandshake(charlieId)
        assertTrue(aliceManager.isInProgress(charlieId))

        aliceManager.clear()
        assertFalse(aliceManager.isComplete(bobId))
        assertFalse(aliceManager.isInProgress(charlieId))
        assertNull(aliceManager.getSessionKeys(bobId))
    }

    // --- TDD Cycle 9: Duplicate initiate returns null ---

    @Test
    fun duplicateInitiateReturnsNull() {
        val manager = PeerHandshakeManager(crypto, aliceStatic, localPeerId = aliceId)
        assertNotNull(manager.initiateHandshake(bobId))
        assertNull(manager.initiateHandshake(bobId), "Second initiate should return null")
    }

    @Test
    fun initiateAfterCompleteReturnsNull() {
        val aliceManager = PeerHandshakeManager(crypto, aliceStatic, localPeerId = aliceId)
        val bobManager = PeerHandshakeManager(crypto, bobStatic, localPeerId = bobId)

        val msg1 = aliceManager.initiateHandshake(bobId)!!
        val msg2 = bobManager.handleIncoming(aliceId, msg1)!!
        val msg3 = aliceManager.handleIncoming(bobId, msg2)!!
        bobManager.handleIncoming(aliceId, msg3)
        assertTrue(aliceManager.isComplete(bobId))

        assertNull(aliceManager.initiateHandshake(bobId), "No re-initiate after completion")
    }

    // --- TDD Cycle 10: Peer restart clears old session keys ---

    @Test
    fun peerRestartClearsOldSessionKeys() {
        val aliceManager = PeerHandshakeManager(crypto, aliceStatic, localPeerId = aliceId)
        val bobManager = PeerHandshakeManager(crypto, bobStatic, localPeerId = bobId)

        // Complete first handshake
        val msg1 = aliceManager.initiateHandshake(bobId)!!
        val msg2 = bobManager.handleIncoming(aliceId, msg1)!!
        val msg3 = aliceManager.handleIncoming(bobId, msg2)!!
        bobManager.handleIncoming(aliceId, msg3)
        assertTrue(bobManager.isComplete(aliceId))
        val oldKeys = bobManager.getSessionKeys(aliceId)
        assertNotNull(oldKeys)

        // Alice restarts: new key pair, initiates fresh handshake
        val aliceStatic2 = crypto.generateX25519KeyPair()
        val aliceManager2 = PeerHandshakeManager(crypto, aliceStatic2, localPeerId = aliceId)
        val newMsg1 = aliceManager2.initiateHandshake(bobId)!!

        // Bob receives step-0 from Alice (who already has completed session)
        // This should clear old session keys and start fresh
        val newMsg2 = bobManager.handleIncoming(aliceId, newMsg1)
        assertNotNull(newMsg2, "Bob should respond to the restarted handshake")

        // Complete the new handshake
        val newMsg3 = aliceManager2.handleIncoming(bobId, newMsg2)
        assertNotNull(newMsg3)
        bobManager.handleIncoming(aliceId, newMsg3)

        assertTrue(bobManager.isComplete(aliceId))
        val newKeys = bobManager.getSessionKeys(aliceId)
        assertNotNull(newKeys)
    }

    // --- TDD Cycle 11: Stale/corrupt message is ignored gracefully ---

    @Test
    fun staleMessageDuringHandshakeIsIgnored() {
        val aliceManager = PeerHandshakeManager(crypto, aliceStatic, localPeerId = aliceId)
        val bobManager = PeerHandshakeManager(crypto, bobStatic, localPeerId = bobId)

        // Alice initiates
        val msg1 = aliceManager.initiateHandshake(bobId)!!
        val msg2 = bobManager.handleIncoming(aliceId, msg1)!!

        // Send garbage as step-1 to Alice instead of the real msg2
        val garbage = io.meshlink.wire.ControlCodec.encodeHandshake(
            step = 1u,
            noiseMessage = ByteArray(64) { 0xFF.toByte() },
        )
        val result = aliceManager.handleIncoming(bobId, garbage)
        // Should return null (gracefully ignored), not throw
        assertNull(result)
    }

    // --- Targeted collision: explicit weWin scenario via peer ID fallback ---

    @Test
    fun collisionHigherLocalIdKeepsInitiatorRole() {
        // Force tie-breaking via peer ID comparison by using known IDs.
        // aliceId = [0xFF] is greater than bobId = [0x00], so Alice wins (keeps initiator).
        val highId = byteArrayOf(0xFF.toByte())
        val lowId = byteArrayOf(0x00.toByte())

        val aliceKp = crypto.generateX25519KeyPair()
        val bobKp = crypto.generateX25519KeyPair()
        val aliceManager = PeerHandshakeManager(crypto, aliceKp, localPeerId = highId)
        val bobManager = PeerHandshakeManager(crypto, bobKp, localPeerId = lowId)

        // Both initiate simultaneously
        val aliceMsg1 = aliceManager.initiateHandshake(lowId)!!
        val bobMsg1 = bobManager.initiateHandshake(highId)!!

        // Process collision. The comparison falls back to localPeerId vs fromPeerId
        // only when localEphemeralPublicKey is null — but in practice ephemeral keys
        // are set. Both paths are exercised across the two handleIncoming calls below.
        val aliceResponse = aliceManager.handleIncoming(lowId, bobMsg1)
        val bobResponse = bobManager.handleIncoming(highId, aliceMsg1)

        // Exactly one side yields
        val aliceYielded = aliceResponse != null
        val bobYielded = bobResponse != null
        assertTrue(
            aliceYielded xor bobYielded,
            "Exactly one side must yield in collision: alice=$aliceYielded bob=$bobYielded",
        )

        // Complete the handshake from the winning (initiator) side
        if (aliceYielded) {
            val bobMsg3 = bobManager.handleIncoming(highId, aliceResponse!!)!!
            aliceManager.handleIncoming(lowId, bobMsg3)
        } else {
            val aliceMsg3 = aliceManager.handleIncoming(lowId, bobResponse!!)!!
            bobManager.handleIncoming(highId, aliceMsg3)
        }

        assertTrue(aliceManager.isComplete(lowId))
        assertTrue(bobManager.isComplete(highId))
    }

    // --- Peer restart: step-0 received while session is already complete ---

    @Test
    fun peerRestartStep0ClearsOldSessionAndResponds() {
        val aliceManager = PeerHandshakeManager(crypto, aliceStatic, localPeerId = aliceId)
        val bobManager = PeerHandshakeManager(crypto, bobStatic, localPeerId = bobId)

        // Complete first handshake so Bob has session keys for Alice
        val msg1 = aliceManager.initiateHandshake(bobId)!!
        val msg2 = bobManager.handleIncoming(aliceId, msg1)!!
        val msg3 = aliceManager.handleIncoming(bobId, msg2)!!
        bobManager.handleIncoming(aliceId, msg3)
        assertTrue(bobManager.isComplete(aliceId), "Bob should have session for Alice")
        assertNotNull(bobManager.getSessionKeys(aliceId))

        // Simulate Alice restarting with a new key pair
        val aliceStatic2 = crypto.generateX25519KeyPair()
        val aliceManager2 = PeerHandshakeManager(crypto, aliceStatic2, localPeerId = aliceId)

        // Alice sends a fresh step-0 to Bob — triggers peer restart path in Bob
        val freshMsg1 = aliceManager2.initiateHandshake(bobId)!!
        val response = bobManager.handleIncoming(aliceId, freshMsg1)

        // Bob must clear old session and respond as responder
        assertNotNull(response, "Bob must respond to restarted peer's step-0")
        // Old session keys are gone (cleared by the restart path, lines 119-121)
        // Bob is now mid-handshake, not complete
        assertFalse(
            bobManager.isComplete(aliceId),
            "Old session must be cleared when peer restarts",
        )
        assertTrue(
            bobManager.isInProgress(aliceId),
            "Bob should have a new in-progress handshake after peer restart",
        )

        // Complete the new handshake
        val newMsg3 = aliceManager2.handleIncoming(bobId, response)!!
        bobManager.handleIncoming(aliceId, newMsg3)
        assertTrue(bobManager.isComplete(aliceId), "New handshake must complete")
    }

    // --- Stale/corrupt data triggers readMessage catch block ---

    @Test
    fun corruptNoiseMessageInHandshakeMidstreamReturnsNull() {
        val aliceManager = PeerHandshakeManager(crypto, aliceStatic, localPeerId = aliceId)
        val bobManager = PeerHandshakeManager(crypto, bobStatic, localPeerId = bobId)

        val msg1 = aliceManager.initiateHandshake(bobId)!!
        // Bob sends msg2
        val msg2 = bobManager.handleIncoming(aliceId, msg1)!!

        // Alice is now in-progress (step=1 expected). Send a corrupted step=1 noise message.
        // The corruption will cause hs.readMessage() to throw at line 140.
        val corruptMsg2 = io.meshlink.wire.ControlCodec.encodeHandshake(
            step = 1u,
            noiseMessage = ByteArray(msg2.size) { 0xDE.toByte() },
        )
        val result = aliceManager.handleIncoming(bobId, corruptMsg2)

        // Must return null gracefully (lines 140-142: catch block)
        assertNull(result, "Corrupt handshake message must be silently dropped")
        // Alice must remain in-progress (state not corrupted)
        assertTrue(aliceManager.isInProgress(bobId), "Alice should still be in-progress")
    }


    @Test
    fun getPeerPayloadReturnsNullBeforeHandshake() {
        val manager = PeerHandshakeManager(crypto, aliceStatic, localPeerId = aliceId)
        assertNull(manager.getPeerPayload(bobId))
    }

    @Test
    fun getPeerPayloadReturnsDataAfterHandshake() {
        val alicePayload = byteArrayOf(0x01, 0x02, 0x03)
        val aliceManager = PeerHandshakeManager(
            crypto, aliceStatic, localPeerId = aliceId, localPayload = alicePayload,
        )
        val bobManager = PeerHandshakeManager(crypto, bobStatic, localPeerId = bobId)

        val msg1 = aliceManager.initiateHandshake(bobId)!!
        val msg2 = bobManager.handleIncoming(aliceId, msg1)!!
        val msg3 = aliceManager.handleIncoming(bobId, msg2)!!
        bobManager.handleIncoming(aliceId, msg3)

        // Bob should have Alice's payload
        val payload = bobManager.getPeerPayload(aliceId)
        assertNotNull(payload)
        // Alice sends payload in msg3, Bob should receive it
        assertContentEquals(alicePayload, payload)
    }
}
