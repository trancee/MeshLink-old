package io.meshlink.util

/**
 * Tiered buffer eviction policy per design.md §4 "Message Buffering."
 *
 * When the buffer is full, messages are evicted in tier order:
 * 1. **Tier 1:** Messages with no known route (unreachable destinations)
 * 2. **Tier 2:** Relay traffic with known routes
 * 3. **Tier 3:** Own outbound messages
 *
 * Within each tier, messages are sorted by:
 *   priority ASC (low before normal before high) →
 *   remaining TTL ASC (closest to expiry first) →
 *   arrival time ASC (oldest first, FIFO tiebreaker)
 */
internal class BufferEvictionPolicy {

    /**
     * Classify a buffered message for eviction ordering.
     */
    data class BufferedMessage(
        val id: String,
        val priority: Byte,
        val arrivalTimeMillis: Long,
        val ttlMillis: Long,
        val isRelay: Boolean,
        val hasRoute: Boolean,
    ) {
        /** Tier 1 = no-route, Tier 2 = relay w/ route, Tier 3 = own outbound */
        val evictionTier: Int
            get() = when {
                !hasRoute -> 1
                isRelay -> 2
                else -> 3
            }

        fun remainingTtlMillis(nowMillis: Long): Long =
            (arrivalTimeMillis + ttlMillis) - nowMillis
    }

    /**
     * Select the message to evict from [candidates] using tier + priority + TTL ordering.
     * Returns the message that should be evicted, or null if no candidates.
     */
    fun selectEvictionCandidate(
        candidates: List<BufferedMessage>,
        nowMillis: Long,
    ): BufferedMessage? {
        if (candidates.isEmpty()) return null
        return candidates.minWithOrNull(
            compareBy<BufferedMessage> { it.evictionTier }
                .thenBy { it.priority }
                .thenBy { it.remainingTtlMillis(nowMillis) }
                .thenBy { it.arrivalTimeMillis }
        )
    }
}
