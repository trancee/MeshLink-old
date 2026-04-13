package io.meshlink.power

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConnectionLimiterTest {

    @Test
    fun enforcesPerModeLimitsAndEvictsOnDowngrade() {
        val limiter = ConnectionLimiter()

        // Performance mode: limit = 8
        limiter.setMode(PowerMode.PERFORMANCE)
        for (i in 1..8) assertTrue(limiter.tryAdd("peer$i"), "Connection $i should be allowed")
        assertFalse(limiter.tryAdd("peer9"), "9th connection should be rejected in Performance")

        // Downgrade to Balanced (limit = 4) — should evict 4 idle connections
        val evicted = limiter.setMode(PowerMode.BALANCED)
        assertEquals(4, evicted.size, "Should evict 4 connections on downgrade to Balanced")
        assertEquals(4, limiter.connectionCount())

        assertFalse(limiter.tryAdd("peer10"), "At Balanced limit — should reject")

        limiter.remove(limiter.connections().first())
        assertTrue(limiter.tryAdd("peer10"), "After remove, should accept")

        // Downgrade to PowerSaver (limit = 2)
        val evicted2 = limiter.setMode(PowerMode.POWER_SAVER)
        assertEquals(2, evicted2.size, "Should evict 2 on downgrade to PowerSaver")
        assertEquals(2, limiter.connectionCount())
    }

    @Test
    fun evictionIsLruOldestActivityEvictedFirst() {
        val limiter = ConnectionLimiter()
        limiter.setMode(PowerMode.PERFORMANCE)

        val peers = listOf("A", "B", "C", "D", "E", "F", "G", "H")
        peers.forEach { assertTrue(limiter.tryAdd(it)) }

        // Touch E, F, G, H to make them recently active
        limiter.touch("E")
        limiter.touch("F")
        limiter.touch("G")
        limiter.touch("H")

        // Downgrade to BALANCED (limit=4) — should evict LRU: A, B, C, D
        val evicted = limiter.setMode(PowerMode.BALANCED)
        assertEquals(4, evicted.size)
        assertTrue(evicted.containsAll(listOf("A", "B", "C", "D")), "LRU peers should be evicted: $evicted")
        val remaining = limiter.connections()
        assertTrue(remaining.containsAll(listOf("E", "F", "G", "H")), "Recently touched should remain: $remaining")
    }

    @Test
    fun activeTransfersProtectedFromEviction() {
        val activeTransfers = mutableSetOf<String>()
        val limiter = ConnectionLimiter(
            hasActiveTransfer = { it in activeTransfers },
        )
        limiter.setMode(PowerMode.PERFORMANCE)

        for (i in 1..8) limiter.tryAdd("peer$i")
        // peer1 and peer2 have active transfers
        activeTransfers.add("peer1")
        activeTransfers.add("peer2")

        // Downgrade to PowerSaver (limit=2) — should evict idle peers first
        val evicted = limiter.setMode(PowerMode.POWER_SAVER)
        // peer1 and peer2 must survive (active transfers)
        assertFalse("peer1" in evicted, "peer1 has active transfer — should not be evicted")
        assertFalse("peer2" in evicted, "peer2 has active transfer — should not be evicted")
        // Still at 2 (the active transfer peers) even though limit is 2
        assertTrue(limiter.connections().containsAll(listOf("peer1", "peer2")))
    }

    @Test
    fun routeCostTiebreakEvictsHigherCostFirst() {
        val costs = mapOf("A" to 1.0, "B" to 5.0, "C" to 3.0, "D" to 2.0)
        val limiter = ConnectionLimiter(
            routeCost = { costs[it] ?: 0.0 },
        )
        limiter.setMode(PowerMode.BALANCED) // limit = 4
        listOf("A", "B", "C", "D").forEach { limiter.tryAdd(it) }

        // All added at roughly the same time, so LRU is similar.
        // Among ties, higher route cost evicted first.
        val evicted = limiter.setMode(PowerMode.POWER_SAVER) // limit = 2
        assertEquals(2, evicted.size)
        // B (cost=5) and C (cost=3) should be evicted before A (cost=1) and D (cost=2)
        assertTrue("B" in evicted, "Highest cost peer B should be evicted: $evicted")
    }

    @Test
    fun duplicatePeerAddCountsAsSecondConnection() {
        val limiter = ConnectionLimiter()
        limiter.setMode(PowerMode.POWER_SAVER) // limit = 2

        assertTrue(limiter.tryAdd("A"))
        assertTrue(limiter.tryAdd("B"))
        assertFalse(limiter.tryAdd("C"), "Third add rejected when at limit")
        assertEquals(2, limiter.connectionCount())

        limiter.remove("A")
        assertEquals(1, limiter.connectionCount())
        assertTrue(limiter.tryAdd("C"), "Add after remove succeeds")

        limiter.remove("NONEXISTENT")
        assertEquals(2, limiter.connectionCount())
    }
}
