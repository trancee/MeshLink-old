package io.meshlink.send

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * Verifies equals/hashCode on [BroadcastDecision.Proceed] which wraps
 * [ByteArray] fields.
 */
class BroadcastDecisionEqualityTest {

    @Test
    fun proceedEqualWhenAllFieldsMatch() {
        val frame = byteArrayOf(0x09, 1, 2, 3)
        val msgId = ByteArray(16) { it.toByte() }
        val a = BroadcastDecision.Proceed(frame.copyOf(), msgId.copyOf())
        val b = BroadcastDecision.Proceed(frame.copyOf(), msgId.copyOf())
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun proceedNotEqualWhenFrameDiffers() {
        val msgId = ByteArray(16) { it.toByte() }
        assertNotEquals(
            BroadcastDecision.Proceed(byteArrayOf(1), msgId.copyOf()),
            BroadcastDecision.Proceed(byteArrayOf(2), msgId.copyOf())
        )
    }

    @Test
    fun proceedNotEqualWhenMessageIdDiffers() {
        val frame = byteArrayOf(1, 2, 3)
        assertNotEquals(
            BroadcastDecision.Proceed(frame.copyOf(), ByteArray(16) { 0 }),
            BroadcastDecision.Proceed(frame.copyOf(), ByteArray(16) { 1 })
        )
    }
}
