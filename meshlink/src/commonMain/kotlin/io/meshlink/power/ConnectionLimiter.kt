package io.meshlink.power

import io.meshlink.util.currentTimeMillis

/**
 * Connection limiter with LRU eviction and active-transfer protection.
 *
 * Per design.md §3 Connection Strategy:
 * 1. **Active transfer** — NEVER evict a connection with an in-flight transfer
 * 2. **Recent activity** — among idle connections, keep the most recently used
 * 3. **Route cost tiebreak** — among connections with identical last-activity, keep lower cost
 *
 * The [hasActiveTransfer] and [routeCost] callbacks are provided by the caller
 * to decouple this class from transfer and routing engines.
 */
class ConnectionLimiter(
    private val limits: Map<PowerMode, Int> = mapOf(
        PowerMode.PERFORMANCE to PowerProfile.PERFORMANCE.maxConnections,
        PowerMode.BALANCED to PowerProfile.BALANCED.maxConnections,
        PowerMode.POWER_SAVER to PowerProfile.POWER_SAVER.maxConnections,
    ),
    private val hasActiveTransfer: (peerId: String) -> Boolean = { false },
    private val routeCost: (peerId: String) -> Double = { 0.0 },
    private val clock: () -> Long = { currentTimeMillis() },
) {
    private var currentLimit = limits[PowerMode.PERFORMANCE] ?: 8

    /** Peer ID → last activity timestamp (monotonic millis). */
    private val peers = LinkedHashMap<String, Long>()

    /** Record activity for a peer (updates LRU position). */
    fun touch(peerId: String) {
        peers[peerId] = clock()
    }

    /** Change power mode. Returns list of evicted peer IDs if limit decreased. */
    fun setMode(mode: PowerMode): List<String> {
        currentLimit = limits[mode] ?: currentLimit
        return evictExcess()
    }

    fun tryAdd(peerId: String): Boolean {
        if (peers.size >= currentLimit) return false
        peers[peerId] = clock()
        return true
    }

    fun remove(peerId: String) {
        peers.remove(peerId)
    }

    fun connectionCount(): Int = peers.size

    fun connections(): List<String> = peers.keys.toList()

    /**
     * Evict connections down to [currentLimit] using the design.md priority:
     * 1. Never evict active transfers
     * 2. Evict least-recently-used idle connections first
     * 3. Tiebreak by route cost (higher cost evicted first)
     */
    private fun evictExcess(): List<String> {
        val evicted = mutableListOf<String>()
        while (peers.size > currentLimit) {
            // Find the best candidate to evict (lowest priority connection)
            val candidate = peers.keys
                .filter { !hasActiveTransfer(it) }
                .sortedWith(
                    compareBy<String> { peers[it] ?: 0L } // oldest activity first
                        .thenByDescending { routeCost(it) } // highest cost first
                )
                .firstOrNull()

            if (candidate != null) {
                peers.remove(candidate)
                evicted.add(candidate)
            } else {
                // All remaining connections have active transfers — stop evicting
                break
            }
        }
        return evicted
    }
}
