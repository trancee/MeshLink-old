package io.meshlink.util

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class BufferEvictionPolicyTest {

    private val policy = BufferEvictionPolicy()
    private val now = 10_000L

    private fun msg(
        id: String,
        priority: Byte = 0,
        arrival: Long = 1_000L,
        ttl: Long = 60_000L,
        isRelay: Boolean = false,
        hasRoute: Boolean = true,
    ) = BufferEvictionPolicy.BufferedMessage(id, priority, arrival, ttl, isRelay, hasRoute)

    @Test
    fun emptyCandidatesReturnsNull() {
        assertNull(policy.selectEvictionCandidate(emptyList(), now))
    }

    @Test
    fun noRouteEvictedBeforeRelayBeforeOwn() {
        val candidates = listOf(
            msg("own", isRelay = false, hasRoute = true),
            msg("relay", isRelay = true, hasRoute = true),
            msg("noroute", isRelay = false, hasRoute = false),
        )
        val evicted = policy.selectEvictionCandidate(candidates, now)
        assertNotNull(evicted)
        assertEquals("noroute", evicted.id, "No-route (tier 1) should be evicted first")
    }

    @Test
    fun withinSameTierLowerPriorityEvictedFirst() {
        val candidates = listOf(
            msg("high", priority = 1, isRelay = true, hasRoute = true),
            msg("normal", priority = 0, isRelay = true, hasRoute = true),
            msg("low", priority = -1, isRelay = true, hasRoute = true),
        )
        val evicted = policy.selectEvictionCandidate(candidates, now)
        assertNotNull(evicted)
        assertEquals("low", evicted.id, "Lowest priority should be evicted first")
    }

    @Test
    fun samePriorityEvictsByRemainingTtlAscending() {
        val candidates = listOf(
            msg("young", arrival = 9_000L, ttl = 60_000L, isRelay = true, hasRoute = true),
            msg("old", arrival = 1_000L, ttl = 60_000L, isRelay = true, hasRoute = true),
        )
        val evicted = policy.selectEvictionCandidate(candidates, now)
        assertNotNull(evicted)
        assertEquals("old", evicted.id, "Older message (less remaining TTL) evicted first")
    }

    @Test
    fun fifoTiebreakerForIdenticalPriorityAndTtl() {
        val candidates = listOf(
            msg("second", arrival = 2_000L, ttl = 60_000L, isRelay = true, hasRoute = true),
            msg("first", arrival = 1_000L, ttl = 60_000L, isRelay = true, hasRoute = true),
        )
        val evicted = policy.selectEvictionCandidate(candidates, now)
        assertNotNull(evicted)
        assertEquals("first", evicted.id, "Oldest arrival (FIFO) evicted as tiebreaker")
    }

    @Test
    fun tierTakesPrecedenceOverPriority() {
        val candidates = listOf(
            msg("own-low", priority = -1, isRelay = false, hasRoute = true),    // tier 3
            msg("relay-high", priority = 1, isRelay = true, hasRoute = true),   // tier 2
            msg("noroute-high", priority = 1, isRelay = false, hasRoute = false), // tier 1
        )
        val evicted = policy.selectEvictionCandidate(candidates, now)
        assertNotNull(evicted)
        assertEquals("noroute-high", evicted.id, "Tier 1 evicted even with high priority")
    }
}
