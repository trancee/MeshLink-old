package io.meshlink.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * Verifies equals/hashCode on model data classes that wrap [ByteArray]
 * fields, ensuring value-based equality rather than reference identity.
 */
class ModelDataClassEqualityTest {

    private val peerId = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)
    private val payload = byteArrayOf(0xCA.toByte(), 0xFE.toByte())

    // ── Message ─────────────────────────────────────────────────

    @Test
    fun messageEqualWhenContentMatches() {
        val a = Message(peerId.copyOf(), payload.copyOf())
        val b = Message(peerId.copyOf(), payload.copyOf())
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun messageNotEqualWhenSenderDiffers() {
        val otherId = byteArrayOf(12, 11, 10, 9, 8, 7, 6, 5, 4, 3, 2, 1)
        assertNotEquals(Message(peerId, payload), Message(otherId, payload.copyOf()))
    }

    @Test
    fun messageNotEqualWhenPayloadDiffers() {
        assertNotEquals(
            Message(peerId.copyOf(), byteArrayOf(1)),
            Message(peerId.copyOf(), byteArrayOf(2))
        )
    }

    // ── PeerEvent ───────────────────────────────────────────────

    @Test
    fun peerFoundEqualWhenPeerIdMatches() {
        val a = PeerEvent.Found(peerId.copyOf())
        val b = PeerEvent.Found(peerId.copyOf())
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun peerFoundNotEqualWhenPeerIdDiffers() {
        val otherId = byteArrayOf(12, 11, 10, 9, 8, 7, 6, 5, 4, 3, 2, 1)
        assertNotEquals(PeerEvent.Found(peerId), PeerEvent.Found(otherId))
    }

    @Test
    fun peerLostEqualWhenPeerIdMatches() {
        val a = PeerEvent.Lost(peerId.copyOf())
        val b = PeerEvent.Lost(peerId.copyOf())
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun peerLostNotEqualWhenPeerIdDiffers() {
        val otherId = byteArrayOf(12, 11, 10, 9, 8, 7, 6, 5, 4, 3, 2, 1)
        assertNotEquals(PeerEvent.Lost(peerId), PeerEvent.Lost(otherId))
    }

    @Test
    fun peerFoundNotEqualToPeerLost() {
        assertNotEquals<PeerEvent>(PeerEvent.Found(peerId.copyOf()), PeerEvent.Lost(peerId.copyOf()))
    }

    // ── TransferProgress ────────────────────────────────────────

    @Test
    fun transferProgressFraction() {
        val p = TransferProgress(MessageId("abcd"), chunksAcked = 3, totalChunks = 10)
        assertEquals(0.3f, p.fraction)
    }

    @Test
    fun transferProgressFractionZeroChunks() {
        val p = TransferProgress(MessageId("abcd"), chunksAcked = 0, totalChunks = 0)
        assertEquals(1f, p.fraction)
    }
}
