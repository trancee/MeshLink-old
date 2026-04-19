package io.meshlink.routing

import io.meshlink.util.ByteArrayKey
import io.meshlink.util.monotonicMillis
import io.meshlink.wire.RoutingCodec

/** Routing lookup result for a destination peer. */
internal sealed interface NextHopResult {
    /** The destination is a direct BLE neighbor. */
    data class Direct(val peerId: ByteArrayKey) : NextHopResult

    /** The destination is reachable via [nextHop]. */
    data class ViaRoute(val nextHop: ByteArrayKey) : NextHopResult

    /** No route to the destination exists. */
    data object Unreachable : NextHopResult
}

/**
 * Babel-style routing engine (RFC 8966 adapted for BLE).
 *
 * Routes are propagated via Hello/Update messages. The feasibility
 * condition (D(B) < FD(A)) guarantees loop-freedom at all times.
 * Triggered updates on topology changes provide fast convergence.
 *
 * Key propagation: each Update carries a 32-byte Ed25519 public key,
 * enabling E2E encryption for non-adjacent peers.
 */
internal class RoutingEngine(
    private val localPeerId: ByteArrayKey,
    private val dedupCapacity: Int = 100_000,
    private val routeCacheTtlMillis: Long = 300_000L,
    private val clock: () -> Long = { monotonicMillis() },
    private val keepaliveIntervalMillis: Long = 15_000L,
) {
    private val routingTable = RoutingTable(
        expiryMillis = routeCacheTtlMillis,
        clock = clock,
        neighborCapFraction = 0.3,
        maxDestinations = 1000,
    )
    val presence: PresenceTracker = PresenceTracker()
    private val dedup = DedupSet(capacity = dedupCapacity, clock = clock)
    private val costCalculator = RouteCostCalculator(
        clock = clock,
        keepaliveIntervalMillis = keepaliveIntervalMillis,
    )

    // Babel feasibility distances: destination → minimum metric ever advertised
    private val feasibilityDistance = mutableMapOf<ByteArrayKey, Double>()

    // Babel sequence number for this node's route announcements
    private var localSeqNo: UShort = 0u

    // Key propagation: destination → Ed25519 public key
    private val peerPublicKeys = mutableMapOf<ByteArrayKey, ByteArray>()

    // Next-hop reliability tracking
    private val nextHopFailures = mutableMapOf<ByteArrayKey, Int>()
    private val nextHopSuccesses = mutableMapOf<ByteArrayKey, Int>()

    companion object {
        /** Metric value representing an unreachable destination (retraction). */
        const val METRIC_INFINITY: UShort = 0xFFFFu

        /** Failure rate above which a relay is deprioritized in route selection. */
        const val REPUTATION_THRESHOLD = 0.5

        /** Minimum delivery samples before reputation affects routing. */
        const val REPUTATION_MIN_SAMPLES = 10

        /**
         * FIND-16: Modular 16-bit sequence number comparison per RFC 8966.
         * Returns true if [a] is strictly newer than [b] using modular distance.
         * The half-space rule: if the unsigned distance (a - b) mod 2^16 is in
         * [1, 0x7FFF], then a is "ahead" of b.
         */
        internal fun isSeqNoNewer(a: UShort, b: UShort): Boolean {
            if (a == b) return false
            val diff = (a - b).toUShort()
            return diff.toInt() in 1..0x7FFF
        }

        /**
         * Returns true if [a] is strictly older than [b] using modular distance.
         */
        internal fun isSeqNoOlder(a: UShort, b: UShort): Boolean = isSeqNoNewer(b, a)
    }

    // ── Presence ──────────────────────────────────────────────────

    fun sweepPresence(seenPeers: Set<ByteArrayKey>): Set<ByteArrayKey> {
        val evicted = presence.sweep(seenPeers)
        for (peerId in evicted) {
            costCalculator.removePeer(peerId)
            feasibilityDistance.remove(peerId)
            peerPublicKeys.remove(peerId)
            nextHopFailures.remove(peerId)
            nextHopSuccesses.remove(peerId)
        }
        return evicted
    }

    // ── Route management ──────────────────────────────────────────

    /**
     * Add or update a route. Includes sanity validation: the advertised cost
     * must be at least the link cost to the next-hop neighbor. Routes with
     * suspiciously low costs (potential blackhole attack) are rejected.
     */
    fun addRoute(
        destination: ByteArrayKey,
        nextHop: ByteArrayKey,
        cost: Double,
        sequenceNumber: UInt,
    ) {
        // Route cost sanity check (FIND-05 mitigation):
        // The cost to reach a destination via a neighbor cannot be lower
        // than the link cost to that neighbor itself.
        val linkCost = if (costCalculator.hasData(nextHop)) costCalculator.computeCost(nextHop) else null
        if (linkCost != null && cost < linkCost && cost >= 0.0) {
            // Suspiciously low cost — clamp to at least the link cost.
            // This prevents trivial blackhole attacks where a malicious peer
            // advertises cost=0.1 for all destinations.
            routingTable.addRoute(destination, nextHop, linkCost, sequenceNumber)
            return
        }
        routingTable.addRoute(destination, nextHop, cost, sequenceNumber)
    }

    /**
     * Resolve the next hop for [destination], factoring in relay reputation.
     *
     * Per design.md §5 Routing Manipulation Mitigation, the routing engine
     * maintains a local-only reputation score per relay based on delivery
     * success rates. If the primary next-hop has a failure rate above
     * [REPUTATION_THRESHOLD] with sufficient data points, an alternative
     * route via a different next-hop is preferred.
     */
    fun resolveNextHop(destination: ByteArrayKey): NextHopResult {
        if (destination in presence.allPeerIds()) {
            return NextHopResult.Direct(destination)
        }
        val candidates = routingTable.routesForDestination(destination)
        if (candidates.isEmpty()) return NextHopResult.Unreachable

        // Pick the best route that doesn't go through a disreputable relay.
        // Fall back to the lowest-cost route if all relays are disreputable.
        val preferred = candidates.firstOrNull { route ->
            val total = (nextHopFailures[route.nextHop] ?: 0) + (nextHopSuccesses[route.nextHop] ?: 0)
            total < REPUTATION_MIN_SAMPLES || nextHopFailureRate(route.nextHop) < REPUTATION_THRESHOLD
        } ?: candidates.first()

        return NextHopResult.ViaRoute(preferred.nextHop)
    }

    // ── Link quality measurement ──────────────────────────────────

    fun recordLinkMeasurement(peerId: ByteArrayKey, rssi: Int, lossRate: Double) {
        costCalculator.recordMeasurement(peerId, rssi, lossRate)
    }

    fun recordStableInterval(peerId: ByteArrayKey) {
        costCalculator.recordStableInterval(peerId)
    }

    fun recordLinkDisconnect(peerId: ByteArrayKey) {
        costCalculator.recordDisconnect(peerId)
    }

    fun computeLinkCost(peerId: ByteArrayKey): Double {
        return costCalculator.computeCost(peerId)
    }

    // ── Deduplication ─────────────────────────────────────────────

    fun isDuplicate(key: ByteArrayKey): Boolean = !dedup.tryInsert(key)

    // ── Babel Hello/Update ────────────────────────────────────────

    /** Build a Hello frame for this peer. */
    fun buildHello(): ByteArray {
        return RoutingCodec.encodeHello(localPeerId.bytes, localSeqNo)
    }

    /** Increment the local sequence number (called periodically). */
    fun bumpSeqNo() {
        localSeqNo++
    }

    /**
     * Handle an inbound Hello. Returns Update frames to send back
     * (full routing table for new neighbors, empty for known ones).
     */
    @Suppress("UnusedParameter")
    fun handleHello(
        fromPeerId: ByteArrayKey,
        senderSeqNo: UShort,
    ): List<ByteArray> {
        val isNew = presence.state(fromPeerId) == null
        presence.peerSeen(fromPeerId)

        if (!isNew) return emptyList()

        // New neighbor — send full routing table as Updates
        return buildFullUpdateSet()
    }

    /**
     * Handle an inbound Update. Applies Babel feasibility condition:
     * a route is accepted only if metric < FD (feasibility distance).
     *
     * Returns the destination's public key if one was propagated, null otherwise.
     */
    fun handleUpdate(
        fromPeerId: ByteArrayKey,
        destination: ByteArrayKey,
        metric: UShort,
        seqNo: UShort,
        publicKey: ByteArray,
    ): ByteArray? {
        // Skip self-routes
        if (destination == localPeerId) return null

        // Route retraction (infinite metric)
        if (metric == METRIC_INFINITY) {
            routingTable.removeRoutesVia(destination, fromPeerId)
            return null
        }

        val linkCost = costCalculator.computeCost(fromPeerId)
        val totalMetric = metric.toDouble() + linkCost

        // Babel feasibility condition (RFC 8966 §2.4):
        // Accept if seqno is strictly newer, or (same/newer seqno AND metric < FD)
        val fd = feasibilityDistance[destination]
        val existing = routingTable.bestRoute(destination)

        if (existing != null && fd != null) {
            val existingSeqNo = existing.sequenceNumber.toUShort()
            // FIND-16: Use modular arithmetic for seqno comparison per RFC 8966.
            // Sequence numbers are 16-bit and wrap around (65535 → 0). Straight
            // comparison `seqNo < existingSeqNo` breaks at the wrap boundary.
            if (isSeqNoOlder(seqNo, existingSeqNo)) return null // older seqNo → reject
            if (seqNo == existingSeqNo && totalMetric >= fd) return null // not feasible
            // FIND-08: When seqNo is strictly newer, reset FD for the new epoch.
            // A stale FD from an old seqno could incorrectly reject valid routes.
            if (isSeqNoNewer(seqNo, existingSeqNo)) {
                feasibilityDistance[destination] = totalMetric
            }
        }

        routingTable.addRoute(destination, fromPeerId, totalMetric, seqNo.toUInt())

        // Update feasibility distance (minimum metric ever advertised)
        val currentFd = feasibilityDistance[destination]
        if (currentFd == null || totalMetric < currentFd) {
            feasibilityDistance[destination] = totalMetric
        }

        // Store propagated public key
        if (publicKey.isNotEmpty() && !publicKey.all { it == 0.toByte() }) {
            peerPublicKeys[destination] = publicKey.copyOf()
            return publicKey
        }
        return null
    }

    /** Build Update frames for the full routing table (for new neighbor). */
    fun buildFullUpdateSet(): List<ByteArray> {
        val updates = mutableListOf<ByteArray>()
        // Advertise self with metric 0
        val selfKey = peerPublicKeys[localPeerId] ?: ByteArray(32)
        updates.add(RoutingCodec.encodeUpdate(localPeerId.bytes, 0u, localSeqNo, selfKey))
        // Advertise all known routes
        for (route in routingTable.allBestRoutes()) {
            val destKey = peerPublicKeys[route.destination] ?: ByteArray(32)
            updates.add(
                RoutingCodec.encodeUpdate(
                    route.destination.bytes,
                    route.cost.toInt().coerceIn(0, 65534).toUShort(),
                    route.sequenceNumber.toUShort(),
                    destKey,
                )
            )
        }
        return updates
    }

    /**
     * Build a retraction Update for a destination that is no longer reachable.
     * Replaces AODV's missing RERR — sends metric=0xFFFF to notify neighbors.
     */
    fun buildRetraction(destination: ByteArrayKey): ByteArray {
        val destKey = peerPublicKeys[destination] ?: ByteArray(32)
        return RoutingCodec.encodeUpdate(
            destination.bytes,
            METRIC_INFINITY,
            routingTable.bestRoute(destination)?.sequenceNumber?.toUShort() ?: 0u,
            destKey,
        )
    }

    // ── Key propagation ───────────────────────────────────────────

    /** Store a public key for a peer (e.g., from Noise XX handshake). */
    fun registerPublicKey(peerId: ByteArrayKey, publicKey: ByteArray) {
        peerPublicKeys[peerId] = publicKey.copyOf()
    }

    /** Get the stored public key for a peer, if known. */
    fun getPublicKey(peerId: ByteArrayKey): ByteArray? = peerPublicKeys[peerId]

    // ── Route queries ───────────────────────────────────────

    fun bestRoute(destination: ByteArrayKey): RoutingTable.Route? =
        routingTable.bestRoute(destination)

    fun allBestRoutes(): List<RoutingTable.Route> = routingTable.allBestRoutes()

    // ── Health ─────────────────────────────────────────────

    val routeCount: Int get() = routingTable.size()
    val peerCount: Int get() = presence.allPeerIds().size
    val connectedPeerCount: Int get() = presence.connectedPeerIds().size
    val dedupSize: Int get() = dedup.size()
    fun avgCost(): Double = routingTable.avgCost()

    // ── Next-hop reliability tracking ──────────────────────

    fun recordNextHopFailure(nextHopId: ByteArrayKey) {
        nextHopFailures[nextHopId] = (nextHopFailures[nextHopId] ?: 0) + 1
    }

    fun recordNextHopSuccess(nextHopId: ByteArrayKey) {
        nextHopSuccesses[nextHopId] = (nextHopSuccesses[nextHopId] ?: 0) + 1
    }

    fun nextHopFailureRate(nextHopId: ByteArrayKey): Double {
        val failures = nextHopFailures[nextHopId] ?: 0
        val successes = nextHopSuccesses[nextHopId] ?: 0
        val total = failures + successes
        if (total == 0) return 0.0
        return failures.toDouble() / total
    }

    fun nextHopFailureCount(nextHopId: ByteArrayKey): Int =
        nextHopFailures[nextHopId] ?: 0

    // ── Cleanup ──────────────────────────────────────────

    fun clear() {
        routingTable.clear()
        presence.clear()
        dedup.clear()
        nextHopFailures.clear()
        nextHopSuccesses.clear()
        costCalculator.clear()
        feasibilityDistance.clear()
        peerPublicKeys.clear()
        localSeqNo = 0u
    }

    fun clearDedup() {
        dedup.clear()
    }
}
