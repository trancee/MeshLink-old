package io.meshlink.util

internal class RateLimiter(
    private val maxEvents: Int,
    private val windowMillis: Long,
    private val clock: () -> Long = { monotonicMillis() },
) {
    private val events = mutableMapOf<ByteArrayKey, ArrayDeque<Long>>()

    fun tryAcquire(key: ByteArrayKey): Boolean {
        val now = clock()
        val timestamps = events.getOrPut(key) { ArrayDeque() }
        while (timestamps.isNotEmpty() && now - timestamps.first() > windowMillis) {
            timestamps.removeFirst()
        }
        if (timestamps.size >= maxEvents) {
            return false
        }
        timestamps.addLast(now)
        return true
    }

    /**
     * Remove keys whose timestamp deques are empty (no recent activity).
     * Returns the number of dormant keys evicted.
     */
    fun sweepDormant(): Int {
        val dormant = events.entries.filter { it.value.isEmpty() }
        for ((key, _) in dormant) events.remove(key)
        return dormant.size
    }
}
