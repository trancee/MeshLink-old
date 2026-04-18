package io.meshlink.delivery

import io.meshlink.util.ByteArrayKey
import kotlin.test.*

/**
 * Comprehensive equals() coverage tests for delivery data classes.
 * Tests all branches: equals(null), equals(different type), equals(same reference),
 * equals(different field values), equals(same field values), hashCode consistency.
 */
class DeliveryCoverageTest {

    @Test fun testAckResultConfirmedAndRelayEquals() {
        val messageId1 = ByteArrayKey(ByteArray(16) { 1 })
        val messageId2 = ByteArrayKey(ByteArray(16) { 2 })
        val relayTo1 = ByteArray(12) { 3 }
        val relayTo2 = ByteArray(12) { 4 }

        val a = AckResult.ConfirmedAndRelay(messageId1, relayTo1)
        val b = AckResult.ConfirmedAndRelay(messageId1, relayTo1.copyOf()) // same values
        val c = AckResult.ConfirmedAndRelay(messageId2, relayTo1) // different messageId
        val d = AckResult.ConfirmedAndRelay(messageId1, relayTo2) // different relayTo

        // Test equals branches
        assertTrue(a == a) // same reference
        assertTrue(a == b) // same values
        assertFalse(a == c) // different messageId
        assertFalse(a == d) // different relayTo
        assertFalse(a.equals(null)) // null
        assertFalse(a.equals("string")) // different type

        // Test against other sealed variants
        val confirmed = AckResult.Confirmed(messageId1)
        val late = AckResult.Late(messageId1)
        assertFalse(a.equals(confirmed))
        assertFalse(a.equals(late))

        // Test hashCode consistency
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test fun testPendingMessageEquals() {
        val recipient1 = ByteArray(12) { 1 }
        val payload1 = ByteArray(20) { 2 }
        val messageId1 = ByteArray(16) { 3 }
        val timestamp1 = 1000L

        val recipient2 = ByteArray(12) { 4 }
        val payload2 = ByteArray(20) { 5 }
        val messageId2 = ByteArray(16) { 6 }
        val timestamp2 = 2000L

        val a = PendingMessage(recipient1, payload1, messageId1, timestamp1)
        val b = PendingMessage(recipient1.copyOf(), payload1.copyOf(), messageId1.copyOf(), timestamp1) // same values
        val c = PendingMessage(recipient2, payload1, messageId1, timestamp1) // different recipient
        val d = PendingMessage(recipient1, payload2, messageId1, timestamp1) // different payload
        val e = PendingMessage(recipient1, payload1, messageId2, timestamp1) // different messageId
        val f = PendingMessage(recipient1, payload1, messageId1, timestamp2) // different timestamp

        // Test equals branches
        assertTrue(a == a) // same reference
        assertTrue(a == b) // same values
        assertFalse(a == c) // different recipient
        assertFalse(a == d) // different payload
        assertFalse(a == e) // different messageId
        assertFalse(a == f) // different timestamp
        assertFalse(a.equals(null)) // null
        assertFalse(a.equals("string")) // different type

        // Test hashCode consistency
        assertEquals(a.hashCode(), b.hashCode())
    }
}