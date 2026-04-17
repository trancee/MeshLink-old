package io.meshlink.wire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * Verifies equals/hashCode on wire message data classes that wrap [ByteArray]
 * fields, covering equality branches missed by codec round-trip tests.
 */
class WireDataClassEqualityTest {

    private val key32 = ByteArray(32) { it.toByte() }
    private val sig64 = ByteArray(64) { it.toByte() }
    private val msgId = ByteArray(16) { it.toByte() }
    private val keyHash = ByteArray(12) { it.toByte() }

    // ── RotationAnnouncement.RotationMessage ────────────────────

    @Test
    fun rotationMessageEqualWhenAllFieldsMatch() {
        val a = RotationAnnouncement.RotationMessage(
            oldX25519Key = key32.copyOf(),
            newX25519Key = key32.copyOf(),
            oldEd25519Key = key32.copyOf(),
            newEd25519Key = key32.copyOf(),
            timestampMillis = 12345u,
            signature = sig64.copyOf()
        )
        val b = RotationAnnouncement.RotationMessage(
            oldX25519Key = key32.copyOf(),
            newX25519Key = key32.copyOf(),
            oldEd25519Key = key32.copyOf(),
            newEd25519Key = key32.copyOf(),
            timestampMillis = 12345u,
            signature = sig64.copyOf()
        )
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun rotationMessageNotEqualWhenTimestampDiffers() {
        val a = RotationAnnouncement.RotationMessage(
            key32.copyOf(), key32.copyOf(), key32.copyOf(), key32.copyOf(),
            timestampMillis = 1u, signature = sig64.copyOf()
        )
        val b = RotationAnnouncement.RotationMessage(
            key32.copyOf(), key32.copyOf(), key32.copyOf(), key32.copyOf(),
            timestampMillis = 2u, signature = sig64.copyOf()
        )
        assertNotEquals(a, b)
    }

    @Test
    fun rotationMessageNotEqualWhenKeyDiffers() {
        val otherKey = ByteArray(32) { (it + 1).toByte() }
        val a = RotationAnnouncement.RotationMessage(
            key32.copyOf(), key32.copyOf(), key32.copyOf(), key32.copyOf(),
            timestampMillis = 1u, signature = sig64.copyOf()
        )
        val b = RotationAnnouncement.RotationMessage(
            otherKey, key32.copyOf(), key32.copyOf(), key32.copyOf(),
            timestampMillis = 1u, signature = sig64.copyOf()
        )
        assertNotEquals(a, b)
    }

    // ── ResumeRequestMessage ────────────────────────────────────

    @Test
    fun resumeRequestEqualWhenAllFieldsMatch() {
        val a = ResumeRequestMessage(msgId.copyOf(), bytesReceived = 1024u)
        val b = ResumeRequestMessage(msgId.copyOf(), bytesReceived = 1024u)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun resumeRequestNotEqualWhenBytesReceivedDiffers() {
        assertNotEquals(
            ResumeRequestMessage(msgId.copyOf(), bytesReceived = 1024u),
            ResumeRequestMessage(msgId.copyOf(), bytesReceived = 2048u)
        )
    }

    @Test
    fun resumeRequestNotEqualWhenMessageIdDiffers() {
        val otherId = ByteArray(16) { 0xFF.toByte() }
        assertNotEquals(
            ResumeRequestMessage(msgId, bytesReceived = 1024u),
            ResumeRequestMessage(otherId, bytesReceived = 1024u)
        )
    }

    @Test
    fun resumeRequestWithExtensions() {
        val ext = listOf(TlvEntry(0x80u, byteArrayOf(1, 2, 3)))
        val a = ResumeRequestMessage(msgId.copyOf(), 0u, ext)
        val b = ResumeRequestMessage(msgId.copyOf(), 0u, ext)
        assertEquals(a, b)
    }

    // ── AdvertisementPayload ────────────────────────────────────

    @Test
    fun advertisementPayloadEqualWhenAllFieldsMatch() {
        val a = AdvertisementPayload(1, 0, 0, keyHash.copyOf(), meshHash = 42u, l2capPsm = 128)
        val b = AdvertisementPayload(1, 0, 0, keyHash.copyOf(), meshHash = 42u, l2capPsm = 128)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun advertisementPayloadNotEqualWhenKeyHashDiffers() {
        val otherHash = ByteArray(12) { 0xFF.toByte() }
        assertNotEquals(
            AdvertisementPayload(1, 0, 0, keyHash),
            AdvertisementPayload(1, 0, 0, otherHash)
        )
    }

    @Test
    fun advertisementPayloadNotEqualWhenVersionDiffers() {
        assertNotEquals(
            AdvertisementPayload(1, 0, 0, keyHash.copyOf()),
            AdvertisementPayload(2, 0, 0, keyHash.copyOf())
        )
    }

    @Test
    fun advertisementPayloadNotEqualWhenPsmDiffers() {
        assertNotEquals(
            AdvertisementPayload(1, 0, 0, keyHash.copyOf(), l2capPsm = 128),
            AdvertisementPayload(1, 0, 0, keyHash.copyOf(), l2capPsm = 256)
        )
    }
}
