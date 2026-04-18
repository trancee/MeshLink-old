package io.meshlink.send

import kotlin.test.*

/**
 * Coverage tests for send-related data classes.
 * Targets uncovered equality edge cases in BroadcastDecision.
 */
class SendDataClassCoverageTest {

    // ── BroadcastDecision Coverage ──

    @Test fun testBroadcastDecisionBufferFull() {
        val bufferFull1 = BroadcastDecision.BufferFull
        val bufferFull2 = BroadcastDecision.BufferFull

        assertEquals(bufferFull1, bufferFull2)
        assertTrue(bufferFull1.toString().contains("BufferFull"))
    }

    @Test fun testBroadcastDecisionRateLimited() {
        val rateLimited1 = BroadcastDecision.RateLimited
        val rateLimited2 = BroadcastDecision.RateLimited

        assertEquals(rateLimited1, rateLimited2)
        assertTrue(rateLimited1.toString().contains("RateLimited"))
    }

    @Test fun testBroadcastDecisionProceed() {
        val frame1 = byteArrayOf(1, 2, 3, 4)
        val frame2 = byteArrayOf(5, 6, 7, 8)
        val messageId1 = byteArrayOf(10, 11, 12, 13)
        val messageId2 = byteArrayOf(14, 15, 16, 17)

        val proceed1 = BroadcastDecision.Proceed(frame1, messageId1)
        val proceed2 = BroadcastDecision.Proceed(frame1, messageId1)
        val proceed3 = BroadcastDecision.Proceed(frame2, messageId1) // Different frame
        val proceed4 = BroadcastDecision.Proceed(frame1, messageId2) // Different messageId

        // Test custom equals implementation
        assertTrue(proceed1.equals(proceed2))
        assertFalse(proceed1.equals(proceed3))
        assertFalse(proceed1.equals(proceed4))
        assertFalse(proceed1.equals(null))
        assertFalse(proceed1.equals("not a proceed"))
        assertFalse(proceed1.equals(BroadcastDecision.BufferFull))

        // Test identity
        assertTrue(proceed1.equals(proceed1))

        // Test hashCode consistency
        assertEquals(proceed1.hashCode(), proceed2.hashCode())
    }
}