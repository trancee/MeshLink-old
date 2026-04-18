package io.meshlink.routing

import io.meshlink.util.ByteArrayKey
import io.meshlink.util.currentTimeMillis

/**
 * Babel route cache.
 * Stores routes to mesh destinations with composite cost metric,
 * primary + backup route support, and TTL-based expiry.
 */
internal class RoutingTable(
    private val expiryMillis: Long = Long.MAX_VALUE,
    private val neighborCapFraction: Double = 1.0,
    private val maxDestinations: Int = Int.MAX_VALUE,
    private val clock: () -> Long = { currentTimeMillis() },
) {

    data class Route(
        val destination: ByteArrayKey,
        val nextHop: ByteArrayKey,
        val cost: Double,
        val sequenceNumber: UInt,
        val timestamp: Long,
    )

    // destination → (nextHop → Route)
    private val routes = mutableMapOf<ByteArrayKey, MutableMap<ByteArrayKey, Route>>()

    fun addRoute(destination: ByteArrayKey, nextHop: ByteArrayKey, cost: Double, sequenceNumber: UInt) {
        // Sanity validation
        if (cost < 0.0 || cost.isNaN()) return
        if (cost.isInfinite()) return // Use Double.MAX_VALUE for withdrawals, not Infinity
        if (cost > MAX_ROUTE_COST && cost != Double.MAX_VALUE) return

        val existing = routes[destination]
        if (existing != null) {
            val maxSeqNum = existing.values.maxOf { it.sequenceNumber }
            // FIND-16: Use modular arithmetic for seqno comparison.
            // Sequence numbers wrap around (65535 → 0) after ~18h of operation.
            val seqA = sequenceNumber.toUShort()
            val seqB = maxSeqNum.toUShort()
            if (RoutingEngine.isSeqNoOlder(seqA, seqB)) return
            if (RoutingEngine.isSeqNoNewer(seqA, seqB)) {
                // Remove only routes from the SAME next-hop with the old seqno.
                // Routes from other neighbors are preserved as fallback until
                // those neighbors propagate their own update with the new seqno.
                // This prevents transient route gaps in BLE meshes where
                // updates propagate asynchronously via different neighbors.
                existing.remove(nextHop)
            }
        }

        // Per-neighbor cap: count distinct destinations this neighbor announces
        if (existing?.containsKey(nextHop) != true) {
            val cap = (maxDestinations * neighborCapFraction).toInt().coerceAtLeast(1)
            val neighborDestCount = routes.count { (_, nextHops) -> nextHops.containsKey(nextHop) }
            if (neighborDestCount >= cap) return // reject excess
        }

        val now = clock()
        val route = Route(destination, nextHop, cost, sequenceNumber, now)
        routes.getOrPut(destination) { mutableMapOf() }[nextHop] = route
    }

    fun bestRoute(destination: ByteArrayKey): Route? {
        return routesForDestination(destination).firstOrNull()
    }

    /**
     * All non-expired routes to [destination], sorted by newest sequence
     * number first, then lowest cost. This ensures newer-seqno routes
     * (from neighbors that have propagated the latest update) are always
     * preferred, while older-seqno routes from slower neighbors serve as
     * fallback until they are superseded.
     */
    fun routesForDestination(destination: ByteArrayKey): List<Route> {
        val now = clock()
        val destRoutes = routes[destination] ?: return emptyList()
        destRoutes.values.removeAll { now - it.timestamp > expiryMillis }
        if (destRoutes.isEmpty()) {
            routes.remove(destination)
            return emptyList()
        }
        return destRoutes.values.sortedWith(
            // H8-FIX: Use modular sequence number comparison for correct ordering
            // at wraparound boundaries (65535 → 0), instead of raw UInt comparison
            // which would prefer the stale 65535 over the fresh 0.
            Comparator<Route> { a, b ->
                val seqA = a.sequenceNumber.toUShort()
                val seqB = b.sequenceNumber.toUShort()
                when {
                    seqA == seqB -> 0
                    RoutingEngine.isSeqNoNewer(seqA, seqB) -> -1 // a is newer → sort first
                    else -> 1
                }
            }.thenBy { it.cost }
        )
    }

    fun removeRoute(destination: ByteArrayKey, nextHop: ByteArrayKey) {
        val destRoutes = routes[destination] ?: return
        destRoutes.remove(nextHop)
        if (destRoutes.isEmpty()) routes.remove(destination)
    }

    fun removeRoutesVia(destination: ByteArrayKey, nextHop: ByteArrayKey) {
        removeRoute(destination, nextHop)
    }

    fun avgCost(): Double {
        val allRoutes = routes.values.flatMap { it.values }
        if (allRoutes.isEmpty()) return 0.0
        return allRoutes.map { it.cost }.average()
    }

    fun allBestRoutes(): List<Route> {
        return routes.keys.mapNotNull { bestRoute(it) }
    }

    fun clear() {
        routes.clear()
    }

    fun size(): Int = routes.size

    companion object {
        const val MAX_ROUTE_COST = 1_000_000.0
    }
}
