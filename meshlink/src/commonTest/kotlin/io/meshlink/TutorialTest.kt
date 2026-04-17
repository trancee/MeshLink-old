package io.meshlink

import io.meshlink.config.meshLinkConfig
import io.meshlink.crypto.CryptoProvider
import io.meshlink.model.MessageId
import io.meshlink.model.SendResult
import io.meshlink.transport.VirtualMeshTransport
import io.meshlink.util.toHex
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Runnable companion to `docs/tutorial.md`.
 *
 * This test mirrors the "Putting It All Together" code block in the tutorial.
 * If the tutorial code is updated, this file must be updated in lockstep so
 * the tutorial never drifts from a passing test.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TutorialTest {

    @Test
    fun firstMeshChat() = runTest {
        // ── 1. Create peers ──
        val aliceId = ByteArray(12) { (0xA0 + it).toByte() }
        val bobId   = ByteArray(12) { (0xB0 + it).toByte() }

        val aliceTransport = VirtualMeshTransport(aliceId)
        val bobTransport   = VirtualMeshTransport(bobId)
        aliceTransport.linkTo(bobTransport)

        val crypto = CryptoProvider()
        val config = meshLinkConfig {
            requireEncryption = false
            keepaliveIntervalMillis = 0L
            deliveryTimeoutMillis = 0L
        }

        val alice = MeshLink(aliceTransport, config, coroutineContext, crypto = crypto)
        val bob   = MeshLink(bobTransport, config, coroutineContext, crypto = crypto)

        // ── 2. Start the mesh ──
        alice.start().getOrThrow()
        bob.start().getOrThrow()
        assertEquals(MeshLink.LifecycleState.RUNNING, alice.state)
        advanceUntilIdle()

        // ── 3. Discover peers ──
        aliceTransport.simulateDiscovery(bobId)
        bobTransport.simulateDiscovery(aliceId)
        advanceUntilIdle()

        // After the Noise XX handshake, keys are exchanged
        assertNotNull(alice.peerPublicKey(bobId.toHex()))
        assertNotNull(bob.peerPublicKey(aliceId.toHex()))

        // ── 4. Send a message ──
        val receiveJob = launch {
            val msg = bob.messages.first()
            assertContentEquals(aliceId, msg.senderId)
            assertEquals("Hello from the mesh!", msg.payload.decodeToString())
        }

        // ── 5. Track delivery ──
        var confirmedId: MessageId? = null
        val confirmJob = launch {
            confirmedId = alice.deliveryConfirmations.first()
        }
        advanceUntilIdle()

        val result = alice.send(bobId, "Hello from the mesh!".encodeToByteArray())
        assertTrue(result.isSuccess)
        val sendResult = result.getOrThrow()
        assertIs<SendResult.Sent>(sendResult)
        advanceUntilIdle()

        receiveJob.join()
        confirmJob.join()

        assertEquals(sendResult.messageId, confirmedId)

        // ── 6. Clean up ──
        alice.stop()
        bob.stop()
        assertEquals(MeshLink.LifecycleState.STOPPED, alice.state)
    }
}
