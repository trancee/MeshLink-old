package io.meshlink.model

import kotlin.test.*

/**
 * Comprehensive equals() coverage tests for model data classes.
 * Tests all branches: equals(null), equals(different type), equals(same reference),
 * equals(different field values), equals(same field values), hashCode consistency.
 */
class ModelCoverageTest {

    @Test fun testKeyChangeEventEquals() {
        val peerId1 = ByteArray(12) { 1 }
        val previousKey1 = ByteArray(32) { 2 }
        val newKey1 = ByteArray(32) { 3 }

        val peerId2 = ByteArray(12) { 4 }
        val previousKey2 = ByteArray(32) { 5 }
        val newKey2 = ByteArray(32) { 6 }

        val a = KeyChangeEvent(peerId1, previousKey1, newKey1)
        val b = KeyChangeEvent(peerId1.copyOf(), previousKey1.copyOf(), newKey1.copyOf()) // same values
        val c = KeyChangeEvent(peerId2, previousKey1, newKey1) // different peerId
        val d = KeyChangeEvent(peerId1, previousKey2, newKey1) // different previousKey
        val e = KeyChangeEvent(peerId1, previousKey1, newKey2) // different newKey

        // Test equals branches
        assertTrue(a == a) // same reference
        assertTrue(a == b) // same values
        assertFalse(a == c) // different peerId
        assertFalse(a == d) // different previousKey
        assertFalse(a == e) // different newKey
        assertFalse(a.equals(null)) // null
        assertFalse(a.equals("string")) // different type

        // Test hashCode consistency
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test fun testMessageEquals() {
        val senderId1 = ByteArray(12) { 1 }
        val payload1 = ByteArray(20) { 2 }
        val senderId2 = ByteArray(12) { 3 }
        val payload2 = ByteArray(20) { 4 }

        val a = Message(senderId1, payload1)
        val b = Message(senderId1.copyOf(), payload1.copyOf()) // same values
        val c = Message(senderId2, payload1) // different senderId
        val d = Message(senderId1, payload2) // different payload

        // Test equals branches
        assertTrue(a == a) // same reference
        assertTrue(a == b) // same values
        assertFalse(a == c) // different senderId
        assertFalse(a == d) // different payload
        assertFalse(a.equals(null)) // null
        assertFalse(a.equals("string")) // different type

        // Test hashCode consistency
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test fun testPeerEventLostEquals() {
        val peerId1 = ByteArray(12) { 1 }
        val peerId2 = ByteArray(12) { 2 }

        val a = PeerEvent.Lost(peerId1)
        val b = PeerEvent.Lost(peerId1.copyOf()) // same peerId
        val c = PeerEvent.Lost(peerId2) // different peerId

        // Test equals branches
        assertTrue(a == a) // same reference
        assertTrue(a == b) // same peerId
        assertFalse(a == c) // different peerId
        assertFalse(a.equals(null)) // null
        assertFalse(a.equals("string")) // different type

        // Test against other sealed variants
        val found = PeerEvent.Found(peerId1)
        assertFalse(a.equals(found))

        // Test hashCode consistency
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test fun testMessageIdFromBytes() {
        val bytes1 = ByteArray(16) { 1 }
        val bytes2 = ByteArray(16) { 2 }

        val msgId1a = MessageId.fromBytes(bytes1)
        val msgId1b = MessageId.fromBytes(bytes1.copyOf()) // same bytes
        val msgId2 = MessageId.fromBytes(bytes2) // different bytes

        // Test equals branches
        assertTrue(msgId1a == msgId1a) // same reference
        assertTrue(msgId1a == msgId1b) // same hex values
        assertFalse(msgId1a == msgId2) // different hex values
        assertFalse(msgId1a.equals(null)) // null (should delegate to value class equals)
        assertFalse(msgId1a.equals("string")) // different type

        // Test hashCode consistency
        assertEquals(msgId1a.hashCode(), msgId1b.hashCode())

        // Test fromBytes validation
        assertFailsWith<IllegalArgumentException> {
            MessageId.fromBytes(ByteArray(15)) // Wrong size
        }
        assertFailsWith<IllegalArgumentException> {
            MessageId.fromBytes(ByteArray(17)) // Wrong size
        }
    }
}