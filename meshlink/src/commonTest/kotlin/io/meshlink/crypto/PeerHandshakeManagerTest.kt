package io.meshlink.crypto

import io.meshlink.wire.WireCodec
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
            val bobMsg3 = bobManager.handleIncoming(aliceId, aliceResponse!!)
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
}
