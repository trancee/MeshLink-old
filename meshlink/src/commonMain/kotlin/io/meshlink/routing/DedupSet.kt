package io.meshlink.routing

import io.meshlink.util.ByteArrayKey

/**
 * Bounded deduplication set with time-windowed TTL expiry.
 * Returns true if the ID is new (accepted), false if duplicate (rejected).
 *
 * Entries expire after [ttlMillis] milliseconds to prevent targeted dedup-eviction attacks.
 * A hard [capacity] cap is still enforced as a safety net.
 */
internal class DedupSet(
    private val capacity: Int = 100_000,
    private val ttlMillis: Long = 300_000L,
    private val clock: () -> Long = { 0L },
) {

    private val seen = LinkedHashMap<ByteArrayKey, Long>()
    private var lastSweepTime = 0L

    /** Minimum interval between sweeps (avoid scanning on every insert). */
    private val sweepIntervalMillis = (ttlMillis / 10).coerceAtLeast(1_000L)

    fun tryInsert(id: ByteArrayKey): Boolean {
        val now = clock()
        if (now - lastSweepTime >= sweepIntervalMillis) {
            sweepExpired(now)
            lastSweepTime = now
        }
        val existingTs = seen[id]
        if (existingTs != null) {
            // Move to end (most recently used)
            seen.remove(id)
            seen[id] = clock()
            return false
        }
        if (seen.size >= capacity) {
            seen.remove(seen.keys.first())
        }
        seen[id] = clock()
        return true
    }

    fun size(): Int = seen.size

    fun clear() {
        seen.clear()
        lastSweepTime = 0L
    }

    private fun sweepExpired(now: Long) {
        val iter = seen.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if ((now - entry.value) >= ttlMillis) {
                iter.remove()
            } else {
                break // LinkedHashMap is insertion-ordered; older entries are first
            }
        }
    }
}
