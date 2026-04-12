package io.meshlink.routing

import io.meshlink.util.ByteArrayKey
import io.meshlink.util.toKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Boundary tests for the routing subsystem. Tests observable behavior
 * through the [RoutingEngine] interface — route resolution, topology
 * changes, and Babel protocol correctness — without reaching into
 * internal components (RoutingTable, PresenceTracker, DedupSet).
 */
class RoutingBoundaryTest {

    private fun peerId(hex: String): ByteArrayKey =
        hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray().toKey()

    private fun engine(clock: () -> Long = { 0L }): RoutingEngine = RoutingEngine(
        localPeerId = peerId("aaaaaaaaaaaaaaaaaaaaaaaa"),
        clock = clock,
    )

    @Test
    fun resolveNextHopReturnsDirectForConnectedNeighbor() {
        val e = engine()
        val neighbor = peerId("bbbbbbbbbbbbbbbbbbbbbbbb")
        e.presence.peerSeen(neighbor)

        val result = e.resolveNextHop(neighbor)
        assertTrue(result is NextHopResult.Direct)
    }

    @Test
    fun resolveNextHopUsesRouteForMultiHopDestination() {
        val e = engine()
        val neighbor = peerId("bbbbbbbbbbbbbbbbbbbbbbbb")
        val destination = peerId("cccccccccccccccccccccccc")

        e.presence.peerSeen(neighbor)
        e.addRoute(destination, neighbor, 2.0, 1u)

        val result = e.resolveNextHop(destination)
        assertTrue(result is NextHopResult.ViaRoute)
        assertEquals(neighbor, (result as NextHopResult.ViaRoute).nextHop)
    }

    @Test
    fun resolveNextHopReturnsUnreachableForUnknownPeer() {
        val e = engine()
        val unknown = peerId("dddddddddddddddddddddd")

        val result = e.resolveNextHop(unknown)
        assertTrue(result is NextHopResult.Unreachable)
    }

    @Test
    fun helloFromNewNeighborTriggersRoutingTableUpdate() {
        val e = engine()
        val neighbor = peerId("bbbbbbbbbbbbbbbbbbbbbbbb")
        // Don't call peerSeen first — the neighbor should be new

        val updates = e.handleHello(
            fromPeerId = neighbor,
            senderSeqNo = 1u,
        )
        // Should include at least a self-route update
        assertTrue(updates.isNotEmpty(), "Hello from new neighbor should trigger routing updates")
    }

    @Test
    fun updateInstallsRouteWhenFeasible() {
        val e = engine()
        val neighbor = peerId("bbbbbbbbbbbbbbbbbbbbbbbb")
        val destination = peerId("cccccccccccccccccccccccc")
        val pubKey = ByteArray(32) { 0x42 }

        e.presence.peerSeen(neighbor)

        val propagatedKey = e.handleUpdate(
            fromPeerId = neighbor,
            destination = destination,
            metric = 1u,
            seqNo = 1u,
            publicKey = pubKey,
        )

        // Route should be installed
        val route = e.bestRoute(destination)
        assertNotNull(route)
        assertEquals(neighbor, route.nextHop)

        // Public key should be propagated
        assertNotNull(propagatedKey)
    }

    @Test
    fun duplicateMessageIsDetected() {
        val e = engine()
        val msgId = peerId("111111111111111111111111")

        // First time: not a duplicate
        val firstSeen = e.isDuplicate(msgId)
        assertTrue(!firstSeen, "First occurrence should not be a duplicate")

        // Second time: is a duplicate
        val secondSeen = e.isDuplicate(msgId)
        assertTrue(secondSeen, "Second occurrence should be a duplicate")
    }

    @Test
    fun sweepPresenceEvictsAfterTwoConsecutiveMisses() {
        val e = engine()
        val peer1 = peerId("bbbbbbbbbbbbbbbbbbbbbbbb")
        val peer2 = peerId("cccccccccccccccccccccccc")

        e.presence.peerSeen(peer1)
        e.presence.peerSeen(peer2)
        assertEquals(2, e.presence.allPeerIds().size)

        // First sweep with only peer1 → peer2 goes to DISCONNECTED (not evicted yet)
        val firstSweep = e.sweepPresence(setOf(peer1))
        assertTrue(firstSweep.isEmpty(), "First sweep should not evict (2-sweep hardening)")
        assertEquals(2, e.presence.allPeerIds().size)

        // Second sweep with only peer1 → peer2 goes DISCONNECTED → GONE (evicted)
        val secondSweep = e.sweepPresence(setOf(peer1))
        assertTrue(peer2 in secondSweep, "Second consecutive miss should evict")
        assertEquals(1, e.presence.allPeerIds().size)
    }

    @Test
    fun retractionRemovesRouteViaNeighbor() {
        val e = engine()
        val neighbor = peerId("bbbbbbbbbbbbbbbbbbbbbbbb")
        val destination = peerId("cccccccccccccccccccccccc")

        e.presence.peerSeen(neighbor)
        e.addRoute(destination, neighbor, 2.0, 1u)
        assertNotNull(e.bestRoute(destination))

        // Handle an Update with metric = 0xFFFF (retraction)
        e.handleUpdate(
            fromPeerId = neighbor,
            destination = destination,
            metric = 0xFFFFu,
            seqNo = 2u,
            publicKey = ByteArray(0),
        )
        assertNull(e.bestRoute(destination))
    }

    @Test
    fun nextHopFailureRateTracksDeliveryOutcomes() {
        val e = engine()
        val hop = peerId("bbbbbbbbbbbbbbbbbbbbbbbb")

        // No data yet → 0.0
        assertEquals(0.0, e.nextHopFailureRate(hop))

        e.recordNextHopSuccess(hop)
        e.recordNextHopSuccess(hop)
        e.recordNextHopFailure(hop)

        // 1 failure out of 3 total
        val rate = e.nextHopFailureRate(hop)
        assertTrue(rate > 0.3 && rate < 0.4, "Expected ~0.33, got $rate")
    }
}
