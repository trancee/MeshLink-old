package io.meshlink.delivery

import io.meshlink.util.ByteArrayKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * Verifies equals/hashCode on delivery pipeline data classes that wrap
 * [ByteArray] fields.
 */
class DeliveryDataClassEqualityTest {

    private val msgKey = ByteArrayKey(ByteArray(16) { it.toByte() })
    private val relay = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)

    // ── AckResult.ConfirmedAndRelay ─────────────────────────────

    @Test
    fun confirmedAndRelayEqualWhenAllFieldsMatch() {
        val a = AckResult.ConfirmedAndRelay(msgKey, relay.copyOf())
        val b = AckResult.ConfirmedAndRelay(msgKey, relay.copyOf())
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun confirmedAndRelayNotEqualWhenRelayDiffers() {
        val otherRelay = byteArrayOf(12, 11, 10, 9, 8, 7, 6, 5, 4, 3, 2, 1)
        assertNotEquals(
            AckResult.ConfirmedAndRelay(msgKey, relay),
            AckResult.ConfirmedAndRelay(msgKey, otherRelay)
        )
    }

    // ── PendingMessage ──────────────────────────────────────────

    @Test
    fun pendingMessageEqualWhenAllFieldsMatch() {
        val recipient = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)
        val payload = byteArrayOf(0xCA.toByte(), 0xFE.toByte())
        val msgId = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15)
        val a = PendingMessage(recipient.copyOf(), payload.copyOf(), msgId.copyOf(), 1000L)
        val b = PendingMessage(recipient.copyOf(), payload.copyOf(), msgId.copyOf(), 1000L)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun pendingMessageNotEqualWhenPayloadDiffers() {
        val recipient = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)
        val msgId = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15)
        assertNotEquals(
            PendingMessage(recipient.copyOf(), byteArrayOf(1), msgId.copyOf(), 1000L),
            PendingMessage(recipient.copyOf(), byteArrayOf(2), msgId.copyOf(), 1000L)
        )
    }

    @Test
    fun pendingMessageNotEqualWhenTimeDiffers() {
        val recipient = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)
        val payload = byteArrayOf(0xCA.toByte())
        val msgId = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15)
        assertNotEquals(
            PendingMessage(recipient.copyOf(), payload.copyOf(), msgId.copyOf(), 1000L),
            PendingMessage(recipient.copyOf(), payload.copyOf(), msgId.copyOf(), 2000L)
        )
    }
}
