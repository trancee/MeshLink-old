package io.meshlink.crypto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * Verifies equals/hashCode on [TrustStore.Snapshot] which holds a
 * [Map] of peer IDs to pinned [ByteArray] public keys.
 */
class TrustStoreSnapshotEqualityTest {

    @Test
    fun snapshotEqualWhenPinsMatch() {
        val pins1 = mapOf("peer1" to byteArrayOf(1, 2, 3), "peer2" to byteArrayOf(4, 5, 6))
        val pins2 = mapOf("peer1" to byteArrayOf(1, 2, 3), "peer2" to byteArrayOf(4, 5, 6))
        val a = TrustStore.Snapshot(TrustMode.STRICT, pins1)
        val b = TrustStore.Snapshot(TrustMode.STRICT, pins2)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun snapshotNotEqualWhenModeDiffers() {
        val pins = mapOf("peer1" to byteArrayOf(1, 2, 3))
        assertNotEquals(
            TrustStore.Snapshot(TrustMode.STRICT, pins),
            TrustStore.Snapshot(TrustMode.SOFT_REPIN, mapOf("peer1" to byteArrayOf(1, 2, 3)))
        )
    }

    @Test
    fun snapshotNotEqualWhenPinValueDiffers() {
        val a = TrustStore.Snapshot(TrustMode.STRICT, mapOf("peer1" to byteArrayOf(1, 2, 3)))
        val b = TrustStore.Snapshot(TrustMode.STRICT, mapOf("peer1" to byteArrayOf(1, 2, 4)))
        assertNotEquals(a, b)
    }

    @Test
    fun snapshotNotEqualWhenPinKeyDiffers() {
        val a = TrustStore.Snapshot(TrustMode.STRICT, mapOf("peer1" to byteArrayOf(1, 2, 3)))
        val b = TrustStore.Snapshot(TrustMode.STRICT, mapOf("peer2" to byteArrayOf(1, 2, 3)))
        assertNotEquals(a, b)
    }

    @Test
    fun snapshotNotEqualWhenSizeDiffers() {
        val a = TrustStore.Snapshot(TrustMode.STRICT, mapOf("peer1" to byteArrayOf(1)))
        val b = TrustStore.Snapshot(
            TrustMode.STRICT,
            mapOf("peer1" to byteArrayOf(1), "peer2" to byteArrayOf(2))
        )
        assertNotEquals(a, b)
    }

    @Test
    fun emptySnapshotsAreEqual() {
        val a = TrustStore.Snapshot(TrustMode.SOFT_REPIN, emptyMap())
        val b = TrustStore.Snapshot(TrustMode.SOFT_REPIN, emptyMap())
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }
}
