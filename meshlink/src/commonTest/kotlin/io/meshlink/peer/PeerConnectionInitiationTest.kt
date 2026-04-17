package io.meshlink.peer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Tests for [PeerLifecycleManager.Companion] — connection initiation
 * tie-breaking logic and unsigned byte comparison utility.
 */
class PeerConnectionInitiationTest {

    // ── compareUnsignedBytes ────────────────────────────────────

    @Test
    fun compareUnsignedBytesEqual() {
        val a = byteArrayOf(0x01, 0x02, 0x03)
        val b = byteArrayOf(0x01, 0x02, 0x03)
        assertEquals(0, PeerLifecycleManager.compareUnsignedBytes(a, b))
    }

    @Test
    fun compareUnsignedBytesFirstGreater() {
        val a = byteArrayOf(0xFF.toByte(), 0x00)
        val b = byteArrayOf(0x01, 0x00)
        assertTrue(PeerLifecycleManager.compareUnsignedBytes(a, b) > 0)
    }

    @Test
    fun compareUnsignedBytesSecondGreater() {
        val a = byteArrayOf(0x01, 0x00)
        val b = byteArrayOf(0xFF.toByte(), 0x00)
        assertTrue(PeerLifecycleManager.compareUnsignedBytes(a, b) < 0)
    }

    @Test
    fun compareUnsignedBytesDifferentLength() {
        val a = byteArrayOf(0x01, 0x02)
        val b = byteArrayOf(0x01, 0x02, 0x03)
        assertTrue(PeerLifecycleManager.compareUnsignedBytes(a, b) < 0)
    }

    @Test
    fun compareUnsignedBytesHighBitTreatedAsUnsigned() {
        // 0x80 = 128 unsigned, -128 signed. Must compare as unsigned.
        val a = byteArrayOf(0x80.toByte())
        val b = byteArrayOf(0x7F)
        assertTrue(
            PeerLifecycleManager.compareUnsignedBytes(a, b) > 0,
            "0x80 (128) should be greater than 0x7F (127) in unsigned comparison"
        )
    }

    @Test
    fun compareUnsignedBytesEmpty() {
        assertEquals(0, PeerLifecycleManager.compareUnsignedBytes(byteArrayOf(), byteArrayOf()))
    }

    // ── shouldInitiate ──────────────────────────────────────────

    private val localKey = ByteArray(12) { 0xFF.toByte() }
    private val remoteKey = ByteArray(12) { 0x01 }
    private val localId = ByteArray(12) { 0xAA.toByte() }
    private val remoteId = ByteArray(12) { 0x55 }

    @Test
    fun lowerPowerModeInitiates() {
        // PERFORMANCE (0) < BALANCED (1) → local should initiate
        assertTrue(
            PeerLifecycleManager.shouldInitiate(
                localPowerMode = 0, remotePowerMode = 1,
                localKeyHash = localKey, remoteKeyHash = remoteKey,
                localPeerId = localId, remotePeerId = remoteId
            )
        )
    }

    @Test
    fun higherPowerModeDoesNotInitiate() {
        // BALANCED (1) > PERFORMANCE (0) → local should NOT initiate
        assertFalse(
            PeerLifecycleManager.shouldInitiate(
                localPowerMode = 1, remotePowerMode = 0,
                localKeyHash = localKey, remoteKeyHash = remoteKey,
                localPeerId = localId, remotePeerId = remoteId
            )
        )
    }

    @Test
    fun samePowerModeFallsBackToKeyHash() {
        // Same power mode → tie-break on key hash. localKey (0xFF...) > remoteKey (0x01...)
        assertTrue(
            PeerLifecycleManager.shouldInitiate(
                localPowerMode = 1, remotePowerMode = 1,
                localKeyHash = localKey, remoteKeyHash = remoteKey,
                localPeerId = localId, remotePeerId = remoteId
            )
        )
    }

    @Test
    fun samePowerModeSmallerKeyHashDoesNotInitiate() {
        // Same power mode, local key hash < remote → should NOT initiate
        assertFalse(
            PeerLifecycleManager.shouldInitiate(
                localPowerMode = 1, remotePowerMode = 1,
                localKeyHash = remoteKey, remoteKeyHash = localKey,
                localPeerId = localId, remotePeerId = remoteId
            )
        )
    }

    @Test
    fun unknownRemotePowerModeFallsBackToKeyHash() {
        assertTrue(
            PeerLifecycleManager.shouldInitiate(
                localPowerMode = 1,
                remotePowerMode = PeerLifecycleManager.POWER_MODE_UNKNOWN,
                localKeyHash = localKey, remoteKeyHash = remoteKey,
                localPeerId = localId, remotePeerId = remoteId
            )
        )
    }

    @Test
    fun nullRemoteKeyHashFallsBackToPeerId() {
        // No key hash → compare peer IDs. localId (0xAA...) > remoteId (0x55...)
        assertTrue(
            PeerLifecycleManager.shouldInitiate(
                localPowerMode = 1, remotePowerMode = 1,
                localKeyHash = localKey, remoteKeyHash = null,
                localPeerId = localId, remotePeerId = remoteId
            )
        )
    }

    @Test
    fun nullRemoteKeyHashSmallerPeerIdDoesNotInitiate() {
        assertFalse(
            PeerLifecycleManager.shouldInitiate(
                localPowerMode = 1, remotePowerMode = 1,
                localKeyHash = localKey, remoteKeyHash = null,
                localPeerId = remoteId, remotePeerId = localId
            )
        )
    }
}
