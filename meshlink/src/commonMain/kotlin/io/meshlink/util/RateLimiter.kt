package io.meshlink.util

internal class RateLimiter(
    private val maxEvents: Int,
    private val windowMillis: Long,
    private val clock: () -> Long = { currentTimeMillis() },
) {
    private val events = mutableMapOf<ByteArrayKey, ArrayDeque<Long>>()

    fun tryAcquire(key: ByteArrayKey): Boolean {
        val now = clock()
        val timestamps = events.getOrPut(key) { ArrayDeque() }
        while (timestamps.isNotEmpty() && now - timestamps.first() > windowMillis) {
            timestamps.removeFirst()
        }
        if (timestamps.isEmpty()) {
            events.remove(key)
            events[key] = ArrayDeque<Long>().also { it.addLast(now) }
            return true
        }
        if (timestamps.size >= maxEvents) {
            return false
        }
        timestamps.addLast(now)
        return true
    }
}
