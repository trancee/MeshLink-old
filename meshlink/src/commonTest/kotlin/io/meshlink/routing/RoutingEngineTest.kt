package io.meshlink.routing

import io.meshlink.util.ByteArrayKey

import io.meshlink.wire.RoutingCodec

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RoutingEngineTest {

    private fun key(s: String) = ByteArrayKey(s.encodeToByteArray())

    /** 12-byte key required by wire codecs for peer IDs in routing frames. */
    private fun peerId(index: Int) = ByteArrayKey(ByteArray(12) { ((index shl 4) + it).toByte() })

    private val localId = peerId(0)
    private fun engine(
        dedupCapacity: Int = 100,
        routeCacheTtlMillis: Long = 60_000L,
        clock: () -> Long = { 0L },
    ) = RoutingEngine(
        localPeerId = localId,
        dedupCapacity = dedupCapacity,
        routeCacheTtlMillis = routeCacheTtlMillis,
        clock = clock,
    )

    // ── 1. Next-hop resolution ────────────────────────────────────

    @Test
    fun directPeerResolvedWithoutRouteTable() {
        val re = engine()
        re.presence.peerSeen(key("peer1"))
        val result = re.resolveNextHop(key("peer1"))
        assertIs<NextHopResult.Direct>(result)
        assertEquals(key("peer1"), result.peerId)
    }

    @Test
    fun routedPeerResolvesViaRouteTable() {
        val re = engine()
        re.addRoute(key("remote"), key("relay"), 2.0, 1u)
        val result = re.resolveNextHop(key("remote"))
        assertIs<NextHopResult.ViaRoute>(result)
        assertEquals(key("relay"), result.nextHop)
    }

    @Test
    fun unknownPeerIsUnreachable() {
        val re = engine()
        assertIs<NextHopResult.Unreachable>(re.resolveNextHop(key("unknown")))
    }

    @Test
    fun directPeerPreferredOverRoute() {
        val re = engine()
        re.presence.peerSeen(key("peer1"))
        re.addRoute(key("peer1"), key("relay"), 5.0, 1u)
        val result = re.resolveNextHop(key("peer1"))
        assertIs<NextHopResult.Direct>(result)
    }

    // ── 5. Deduplication ──────────────────────────────────────────

    @Test
    fun firstMessageIsNotDuplicate() {
        val re = engine()
        assertFalse(re.isDuplicate(key("msg1")))
    }

    @Test
    fun sameMessageIdIsDuplicate() {
        val re = engine()
        re.isDuplicate(key("msg1"))
        assertTrue(re.isDuplicate(key("msg1")))
    }

    @Test
    fun dedupCapacityEvictsOldest() {
        val re = engine(dedupCapacity = 2)
        re.isDuplicate(key("msg1"))
        re.isDuplicate(key("msg2"))
        re.isDuplicate(key("msg3")) // evicts msg1
        assertFalse(re.isDuplicate(key("msg1"))) // msg1 was evicted, so it's "new" (re-insert evicts msg2)
        assertTrue(re.isDuplicate(key("msg3")))  // msg3 still present
    }

    // ── 6. Presence ───────────────────────────────────────────────

    @Test
    fun sweepEvictsMissingPeers() {
        val re = engine()
        re.presence.peerSeen(key("peer1"))
        re.presence.peerSeen(key("peer2"))
        // First sweep with only peer1 seen: peer2 → DISCONNECTED
        re.sweepPresence(setOf(key("peer1")))
        assertEquals(PresenceState.DISCONNECTED, re.presence.state(key("peer2")))
        // Second sweep without peer2: peer2 → evicted
        val presenceEvicted = re.sweepPresence(setOf(key("peer1")))
        assertTrue(key("peer2") in presenceEvicted)
        assertEquals(1, re.peerCount)
    }

    @Test
    fun connectedVsAllPeerIds() {
        val re = engine()
        re.presence.peerSeen(key("peer1"))
        re.presence.peerSeen(key("peer2"))
        re.presence.markDisconnected(key("peer2"))
        assertEquals(setOf(key("peer1")), re.presence.connectedPeerIds())
        assertEquals(setOf(key("peer1"), key("peer2")), re.presence.allPeerIds())
    }

    // ── 7. Health ─────────────────────────────────────────────────

    @Test
    fun healthMetricsReflectState() {
        val re = engine()
        re.presence.peerSeen(key("peer1"))
        re.presence.peerSeen(key("peer2"))
        re.addRoute(key("dest1"), key("relay"), 3.0, 1u)
        assertEquals(2, re.peerCount)
        assertEquals(2, re.connectedPeerCount)
        assertEquals(1, re.routeCount)
        assertEquals(3.0, re.avgCost())
    }

    // ── 8. Clear ──────────────────────────────────────────────────

    @Test
    fun clearResetsAllState() {
        val re = engine()
        re.presence.peerSeen(key("peer1"))
        re.addRoute(key("dest1"), key("relay"), 2.0, 1u)
        re.isDuplicate(key("msg1"))

        re.clear()

        assertEquals(0, re.peerCount)
        assertEquals(0, re.routeCount)
        assertFalse(re.isDuplicate(key("msg1")))
    }

    // ── Next-hop reliability tracking ──────────────────────────────

    @Test
    fun nextHopFailureRateTracksSuccessesAndFailures() {
        val re = RoutingEngine(peerId(0xF0))
        assertEquals(0.0, re.nextHopFailureRate(key("relay01")))

        re.recordNextHopSuccess(key("relay01"))
        re.recordNextHopSuccess(key("relay01"))
        re.recordNextHopFailure(key("relay01"))
        // 1 failure out of 3 total
        assertEquals(1.0 / 3.0, re.nextHopFailureRate(key("relay01")), 0.001)
        assertEquals(1, re.nextHopFailureCount(key("relay01")))
    }

    @Test
    fun nextHopFailureCountersClearedOnClear() {
        val re = RoutingEngine(peerId(0xF0))
        re.recordNextHopFailure(key("relay01"))
        re.recordNextHopSuccess(key("relay01"))
        re.clear()
        assertEquals(0, re.nextHopFailureCount(key("relay01")))
        assertEquals(0.0, re.nextHopFailureRate(key("relay01")))
    }

    // ── RouteCostCalculator integration ─────────────────────────

    @Test
    fun linkMeasurementAffectsRouteInstallationCost() {
        val local = peerId(10)
        val peer = peerId(20)
        val dest = peerId(30)
        val re = RoutingEngine(local, clock = { 1000L })

        // Record a weak signal measurement for the peer
        re.recordLinkMeasurement(peer, rssi = -80, lossRate = 0.1)

        // Use Babel Update to install a route — cost should incorporate link quality
        re.presence.peerSeen(peer)
        val key = ByteArray(32) { 0x11 }
        re.handleUpdate(peer, dest, metric = 1u, seqNo = 1u, publicKey = key)

        // The route to dest via peer should use the composite cost
        val route = re.bestRoute(dest)
        assertNotNull(route)
        // metric(1) + link_cost(6*2.0*1.0 + 3 = 15.0) = 16.0
        assertTrue(route.cost > 1.0, "Cost should be higher than default hop-count 1.0, got ${route.cost}")
    }

    @Test
    fun stableIntervalReducesCost() {
        val local = peerId(0xA0)
        val peer = peerId(0xB0)
        val re = RoutingEngine(local, clock = { 1000L })

        re.recordLinkMeasurement(peer, rssi = -50, lossRate = 0.0)
        val costNew = re.computeLinkCost(peer)

        // After 3 stable intervals, stability penalty decays to 0
        repeat(3) { re.recordStableInterval(peer) }
        val costStable = re.computeLinkCost(peer)

        assertTrue(costStable < costNew, "Stable link should have lower cost: $costStable < $costNew")
    }

    @Test
    fun disconnectResetsCostStability() {
        val local = peerId(0xA0)
        val peer = peerId(0xB0)
        val re = RoutingEngine(local, clock = { 1000L })

        re.recordLinkMeasurement(peer, rssi = -50, lossRate = 0.0)
        repeat(3) { re.recordStableInterval(peer) }
        val costBefore = re.computeLinkCost(peer)

        re.recordLinkDisconnect(peer)
        val costAfter = re.computeLinkCost(peer)

        assertTrue(costAfter > costBefore, "Disconnect should increase cost: $costAfter > $costBefore")
    }

    @Test
    fun defaultCostWhenNoMeasurement() {
        val local = peerId(0xA0)
        val peer = peerId(0xB0)
        val re = RoutingEngine(local, clock = { 1000L })

        assertEquals(RouteCostCalculator.DEFAULT_COST, re.computeLinkCost(peer))
    }

    @Test
    fun sweepClearsLinkState() {
        val local = peerId(0xA0)
        val peer = peerId(0xB0)
        val re = RoutingEngine(local, clock = { 1000L })

        re.presence.peerSeen(peer)
        re.recordLinkMeasurement(peer, rssi = -60, lossRate = 0.0)
        assertTrue(re.computeLinkCost(peer) > RouteCostCalculator.DEFAULT_COST)

        // Sweep with empty set — peer evicted, link state cleared
        re.sweepPresence(emptySet())
        re.sweepPresence(emptySet()) // 2nd sweep for 2-consecutive-miss eviction

        // After eviction, cost returns to default
        assertEquals(RouteCostCalculator.DEFAULT_COST, re.computeLinkCost(peer))
    }

    // ── Babel Hello/Update ──────────────────────────────────────

    @Test
    fun helloFromNewNeighborTriggersFullUpdate() {
        val local = peerId(1)
        val neighbor = peerId(2)
        val re = RoutingEngine(local, clock = { 1000L })

        // First hello from a new neighbor should return update frames
        val updates = re.handleHello(neighbor, senderSeqNo = 1u)
        assertTrue(updates.isNotEmpty(), "Should send routing table to new neighbor")
    }

    @Test
    fun helloFromKnownNeighborReturnsEmpty() {
        val local = peerId(1)
        val neighbor = peerId(2)
        val re = RoutingEngine(local, clock = { 1000L })

        re.handleHello(neighbor, senderSeqNo = 1u) // first hello
        val updates = re.handleHello(neighbor, senderSeqNo = 2u) // second hello
        assertTrue(updates.isEmpty(), "Known neighbor should not trigger full update")
    }

    @Test
    fun updateInstallsRouteAndPropagatesKey() {
        val local = peerId(1)
        val neighbor = peerId(2)
        val dest = peerId(3)
        val destKey = ByteArray(32) { (0xDD + it).toByte() }
        val re = RoutingEngine(local, clock = { 1000L })

        re.presence.peerSeen(neighbor)
        val propagated = re.handleUpdate(neighbor, dest, metric = 2u, seqNo = 1u, publicKey = destKey)

        assertNotNull(propagated, "Should propagate public key")
        assertContentEquals(destKey, propagated)
        assertNotNull(re.bestRoute(dest), "Route should be installed")
        assertContentEquals(destKey, re.getPublicKey(dest))
    }

    @Test
    fun updateFeasibilityRejectsOlderSeqno() {
        val local = peerId(1)
        val neighbor = peerId(2)
        val dest = peerId(3)
        val key = ByteArray(32) { 0x11 }
        val re = RoutingEngine(local, clock = { 1000L })

        re.presence.peerSeen(neighbor)
        re.handleUpdate(neighbor, dest, metric = 5u, seqNo = 10u, publicKey = key)
        val route1 = re.bestRoute(dest)!!

        // Older seqno should be rejected
        re.handleUpdate(neighbor, dest, metric = 1u, seqNo = 5u, publicKey = key)
        val route2 = re.bestRoute(dest)!!
        assertEquals(route1.sequenceNumber, route2.sequenceNumber, "Older seqNo rejected")
    }

    @Test
    fun updateFeasibilityAcceptsNewerSeqno() {
        val local = peerId(1)
        val neighbor = peerId(2)
        val dest = peerId(3)
        val key = ByteArray(32) { 0x11 }
        val re = RoutingEngine(local, clock = { 1000L })

        re.presence.peerSeen(neighbor)
        re.handleUpdate(neighbor, dest, metric = 5u, seqNo = 1u, publicKey = key)

        // Newer seqno should be accepted even with worse metric
        re.handleUpdate(neighbor, dest, metric = 100u, seqNo = 2u, publicKey = key)
        val route = re.bestRoute(dest)!!
        assertEquals(2u, route.sequenceNumber)
    }

    @Test
    fun buildHelloEncodesCorrectly() {
        val local = peerId(1)
        val re = RoutingEngine(local, clock = { 1000L })
        val hello = re.buildHello()
        val decoded = io.meshlink.wire.RoutingCodec.decodeHello(hello)
        assertContentEquals(local.bytes, decoded.sender)
        assertEquals(0u.toUShort(), decoded.seqNo)

        re.bumpSeqNo()
        val hello2 = re.buildHello()
        val decoded2 = io.meshlink.wire.RoutingCodec.decodeHello(hello2)
        assertEquals(1u.toUShort(), decoded2.seqNo)
    }

    @Test
    fun registerAndGetPublicKey() {
        val local = peerId(1)
        val peer = peerId(2)
        val key = ByteArray(32) { 0xAA.toByte() }
        val re = RoutingEngine(local, clock = { 1000L })

        assertNull(re.getPublicKey(peer))
        re.registerPublicKey(peer, key)
        assertContentEquals(key, re.getPublicKey(peer))
    }

    // ── Babel feasibility distance ───────────────────────────

    @Test
    fun feasibilityDistancePreventsLoop() {
        val local = peerId(1)
        val neighbor1 = peerId(2)
        val neighbor2 = peerId(3)
        val dest = peerId(4)
        val key = ByteArray(32) { 0x11 }
        val re = RoutingEngine(local, clock = { 1000L })
        re.presence.peerSeen(neighbor1)
        re.presence.peerSeen(neighbor2)

        // Install route via neighbor1 with metric 3 (becomes FD)
        re.handleUpdate(neighbor1, dest, metric = 3u, seqNo = 1u, publicKey = key)
        val route1 = re.bestRoute(dest)!!

        // Update from neighbor2 with same seqno but metric 5 (>= FD) — rejected
        re.handleUpdate(neighbor2, dest, metric = 5u, seqNo = 1u, publicKey = key)
        val route2 = re.bestRoute(dest)!!
        assertEquals(route1.nextHop, route2.nextHop, "Infeasible update rejected")
    }

    @Test
    fun feasibilityDistanceAllowsBetterMetricSameSeqno() {
        val local = peerId(1)
        val neighbor1 = peerId(2)
        val neighbor2 = peerId(3)
        val dest = peerId(4)
        val key = ByteArray(32) { 0x11 }
        val re = RoutingEngine(local, clock = { 1000L })
        re.presence.peerSeen(neighbor1)
        re.presence.peerSeen(neighbor2)

        // Install route with metric 10 (FD = 10 + link cost)
        re.handleUpdate(neighbor1, dest, metric = 10u, seqNo = 1u, publicKey = key)
        // Better metric from neighbor2 (< FD) — accepted
        re.handleUpdate(neighbor2, dest, metric = 1u, seqNo = 1u, publicKey = key)
        val route = re.bestRoute(dest)!!
        assertEquals(neighbor2, route.nextHop, "Better metric should be accepted")
    }

    // ── Babel retraction ─────────────────────────────────

    @Test
    fun retractionRemovesRoute() {
        val local = peerId(1)
        val neighbor = peerId(2)
        val dest = peerId(3)
        val key = ByteArray(32) { 0x11 }
        val re = RoutingEngine(local, clock = { 1000L })
        re.presence.peerSeen(neighbor)

        re.handleUpdate(neighbor, dest, metric = 5u, seqNo = 1u, publicKey = key)
        assertNotNull(re.bestRoute(dest))

        // Retract with metric = 0xFFFF
        re.handleUpdate(neighbor, dest, metric = 0xFFFFu, seqNo = 1u, publicKey = key)
        assertNull(re.bestRoute(dest), "Retraction should remove route")
    }

    @Test
    fun buildRetractionEncodesInfinityMetric() {
        val local = peerId(1)
        val dest = peerId(2)
        val re = RoutingEngine(local, clock = { 1000L })

        val retraction = re.buildRetraction(dest)
        val decoded = RoutingCodec.decodeUpdate(retraction)
        assertEquals(0xFFFFu.toUShort(), decoded.metric, "Retraction metric should be 0xFFFF")
    }

    // ── Babel periodic update ─────────────────────────────

    @Test
    fun fullUpdateSetIncludesSelfAndRoutes() {
        val local = peerId(1)
        val neighbor = peerId(2)
        val dest = peerId(3)
        val key = ByteArray(32) { 0x22 }
        val re = RoutingEngine(local, clock = { 1000L })
        re.presence.peerSeen(neighbor)
        re.handleUpdate(neighbor, dest, metric = 5u, seqNo = 1u, publicKey = key)

        val updates = re.buildFullUpdateSet()
        // Should include self + 1 route = 2 updates
        assertEquals(2, updates.size, "Full update: self + 1 route")

        val decoded = updates.map { RoutingCodec.decodeUpdate(it) }
        // First update should be self (metric 0)
        assertEquals(0u.toUShort(), decoded[0].metric, "Self route should have metric 0")
    }

    @Test
    fun bumpSeqNoIncrements() {
        val local = peerId(1)
        val re = RoutingEngine(local, clock = { 1000L })

        val hello1 = RoutingCodec.decodeHello(re.buildHello())
        assertEquals(0u.toUShort(), hello1.seqNo)

        re.bumpSeqNo()
        val hello2 = RoutingCodec.decodeHello(re.buildHello())
        assertEquals(1u.toUShort(), hello2.seqNo)

        re.bumpSeqNo()
        re.bumpSeqNo()
        val hello3 = RoutingCodec.decodeHello(re.buildHello())
        assertEquals(3u.toUShort(), hello3.seqNo)
    }

    // ── Relay reputation in resolveNextHop ───────────────────────

    @Test
    fun resolveNextHopSkipsDisreputableRelay() {
        val re = engine()
        val dest = peerId(5)
        val goodRelay = peerId(2)
        val badRelay = peerId(3)

        // Install two routes to dest: one via badRelay (lower cost), one via goodRelay (higher cost)
        re.addRoute(dest, badRelay, 1.0, 1u)
        re.addRoute(dest, goodRelay, 3.0, 1u)

        // Before reputation data, resolveNextHop picks lowest cost (badRelay)
        val before = re.resolveNextHop(dest)
        assertIs<NextHopResult.ViaRoute>(before)
        assertEquals(badRelay, before.nextHop, "Should pick lowest cost before reputation data")

        // Record enough failures to exceed threshold (>50% failure rate, 10+ samples)
        repeat(12) { re.recordNextHopFailure(badRelay) }
        repeat(2) { re.recordNextHopSuccess(badRelay) }
        // badRelay failure rate = 12/14 = 85.7%

        // Now resolveNextHop should skip badRelay and use goodRelay
        val after = re.resolveNextHop(dest)
        assertIs<NextHopResult.ViaRoute>(after)
        assertEquals(goodRelay, after.nextHop, "Should skip disreputable relay (85% failure rate)")
    }

    @Test
    fun resolveNextHopFallsBackToLowestCostWhenAllDisreputable() {
        val re = engine()
        val dest = peerId(5)
        val relay1 = peerId(2)
        val relay2 = peerId(3)

        re.addRoute(dest, relay1, 1.0, 1u)
        re.addRoute(dest, relay2, 3.0, 1u)

        // Both relays disreputable
        repeat(12) { re.recordNextHopFailure(relay1) }
        repeat(12) { re.recordNextHopFailure(relay2) }

        // Falls back to lowest cost
        val result = re.resolveNextHop(dest)
        assertIs<NextHopResult.ViaRoute>(result)
        assertEquals(relay1, result.nextHop, "Should fall back to lowest cost when all are disreputable")
    }

    @Test
    fun resolveNextHopIgnoresReputationBelowMinSamples() {
        val re = engine()
        val dest = peerId(5)
        val relay = peerId(2)

        re.addRoute(dest, relay, 1.0, 1u)

        // 5 failures, 0 successes = 100% failure rate but only 5 samples (below threshold of 10)
        repeat(5) { re.recordNextHopFailure(relay) }

        val result = re.resolveNextHop(dest)
        assertIs<NextHopResult.ViaRoute>(result)
        assertEquals(relay, result.nextHop, "Should not penalize with <10 samples")
    }

    // ── FIND-16: Modular seqno comparison ─────────────────────────

    @Test
    fun isSeqNoNewerHandlesWraparound() {
        // Normal case: 5 is newer than 3
        assertTrue(RoutingEngine.isSeqNoNewer(5u, 3u))
        assertFalse(RoutingEngine.isSeqNoNewer(3u, 5u))

        // Wraparound: 1 is newer than 65534 (wrapped from 65535 → 0 → 1)
        assertTrue(RoutingEngine.isSeqNoNewer(1u, 65534u))
        assertFalse(RoutingEngine.isSeqNoOlder(1u, 65534u))

        // Equal is neither newer nor older
        assertFalse(RoutingEngine.isSeqNoNewer(100u, 100u))
        assertFalse(RoutingEngine.isSeqNoOlder(100u, 100u))

        // Boundary: 0 is newer than 65535 (just wrapped)
        assertTrue(RoutingEngine.isSeqNoNewer(0u, 65535u))
    }

    @Test
    fun handleUpdateAcceptsWrappedSeqNo() {
        val re = engine()
        val dest = peerId(5)
        val from = peerId(2)
        val pubKey = ByteArray(32) { 0x42 }

        // Install route with seqNo near max
        re.handleUpdate(from, dest, 5u, 65534u, pubKey)
        val route1 = re.bestRoute(dest)
        assertNotNull(route1)
        assertEquals(65534u, route1.sequenceNumber)

        // Wrapped seqNo (1) should be accepted as newer, not rejected
        re.handleUpdate(from, dest, 5u, 1u, pubKey)
        val route2 = re.bestRoute(dest)
        assertNotNull(route2)
        assertEquals(1u, route2.sequenceNumber, "Wrapped seqNo=1 should be accepted as newer than 65534")
    }

    // ── FIND-17: Route cost sanity with cost=0.0 ─────────────────

    @Test
    fun routeCostSanityRejectsCostZero() {
        val re = engine()
        val dest = peerId(5)
        val nextHop = peerId(2)

        // Record enough link data so costCalculator has a non-zero link cost
        repeat(5) { re.recordLinkMeasurement(nextHop, -60, 0.0) }
        val linkCost = re.computeLinkCost(nextHop)
        assertTrue(linkCost > 0.0, "Link cost must be positive")

        // cost=0.0 should be clamped to at least linkCost (FIND-17)
        re.addRoute(dest, nextHop, 0.0, 1u)
        val route = re.bestRoute(dest)
        assertNotNull(route)
        assertTrue(route.cost >= linkCost, "cost=0.0 should be clamped to at least link cost")
    }
}
