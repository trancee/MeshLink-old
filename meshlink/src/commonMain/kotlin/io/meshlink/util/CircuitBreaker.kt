package io.meshlink.util

internal class CircuitBreaker(
    private val maxFailures: Int,
    private val windowMillis: Long,
    private val cooldownMillis: Long,
    private val clock: () -> Long = { monotonicMillis() },
) {
    private val failures = ArrayDeque<Long>()
    private var trippedAt: Long? = null

    fun allowAttempt(): Boolean {
        val now = clock()
        val trip = trippedAt
        if (trip != null) {
            return if (now - trip >= cooldownMillis) {
                trippedAt = null
                failures.clear()
                true
            } else {
                false
            }
        }
        return true
    }

    fun recordFailure() {
        val now = clock()
        // Prune in place — oldest entries are at the front
        while (failures.isNotEmpty() && now - failures.first() > windowMillis) {
            failures.removeFirst()
        }
        failures.addLast(now)
        if (failures.size >= maxFailures) {
            trippedAt = now
        }
    }
}
