package io.meshlink.util

import io.meshlink.config.MeshLinkConfig

/** Outcome of a rate-limit or circuit-breaker check. */
internal sealed interface RateLimitResult {
    /** The operation is within limits. */
    data object Allowed : RateLimitResult

    /** The operation was rejected; [scope] and [key] identify which limit was exceeded. */
    data class Limited(val scope: String, val key: String) : RateLimitResult
}

/**
 * Facade consolidating all rate limiters and the circuit breaker behind
 * a unified [RateLimitResult] sealed type. MeshLink delegates all rate
 * checks here and pattern-matches on [Allowed] vs [Limited] to decide
 * whether to proceed or emit diagnostics.
 */
internal class RateLimitPolicy(
    config: MeshLinkConfig,
    private val clock: () -> Long = { monotonicMillis() },
) {
    private val sendLimiter: RateLimiter? =
        if (config.rateLimitMaxSends > 0) {
            RateLimiter(
                config.rateLimitMaxSends,
                config.rateLimitWindowMillis,
                clock,
            )
        } else {
            null
        }

    private val circuitBreaker: CircuitBreaker? =
        if (config.circuitBreakerMaxFailures > 0) {
            CircuitBreaker(
                config.circuitBreakerMaxFailures,
                config.circuitBreakerWindowMillis,
                config.circuitBreakerCooldownMillis,
                clock,
            )
        } else {
            null
        }

    private val broadcastLimiter: RateLimiter? =
        if (config.broadcastRateLimitPerMin > 0) {
            RateLimiter(
                config.broadcastRateLimitPerMin,
                60_000L,
                clock,
            )
        } else {
            null
        }

    private val handshakeLimiter: RateLimiter? =
        if (config.handshakeRateLimitPerSec > 0) RateLimiter(config.handshakeRateLimitPerSec, 1_000L, clock) else null

    private val nackLimiter: RateLimiter? =
        if (config.nackRateLimitPerSec > 0) RateLimiter(config.nackRateLimitPerSec, 1_000L, clock) else null

    private val neighborAggregateLimiter: RateLimiter? =
        if (config.neighborAggregateLimitPerMin > 0) {
            RateLimiter(
                config.neighborAggregateLimitPerMin,
                60_000L,
                clock,
            )
        } else {
            null
        }

    private val senderNeighborLimiter: RateLimiter? =
        if (config.senderNeighborLimitPerMin > 0) {
            RateLimiter(
                config.senderNeighborLimitPerMin,
                60_000L,
                clock,
            )
        } else {
            null
        }

    // ── Per-scope checks ──────────────────────────────────────────

    fun checkSend(recipientId: ByteArrayKey): RateLimitResult =
        check(sendLimiter, "send", recipientId)

    fun checkCircuitBreaker(): RateLimitResult {
        val cb = circuitBreaker ?: return RateLimitResult.Allowed
        return if (cb.allowAttempt()) {
            RateLimitResult.Allowed
        } else {
            RateLimitResult.Limited("circuit_breaker", "transport")
        }
    }

    fun checkBroadcast(): RateLimitResult =
        check(broadcastLimiter, "broadcast", BROADCAST_KEY)

    fun checkHandshake(peerId: ByteArrayKey): RateLimitResult =
        check(handshakeLimiter, "handshake", peerId)

    fun checkNack(peerId: ByteArrayKey): RateLimitResult =
        check(nackLimiter, "nack", peerId)

    fun checkNeighborAggregate(peerId: ByteArrayKey): RateLimitResult =
        check(neighborAggregateLimiter, "neighbor_aggregate", peerId)

    fun checkSenderNeighborRelay(originId: ByteArrayKey, neighborId: ByteArrayKey): RateLimitResult =
        check(senderNeighborLimiter, "sender_neighbor", ByteArrayKey(originId.bytes + neighborId.bytes))

    // ── Circuit breaker failure recording ─────────────────────────

    fun recordTransportFailure() {
        circuitBreaker?.recordFailure()
    }

    // ── Internal ──────────────────────────────────────────────────

    private fun check(limiter: RateLimiter?, scope: String, key: ByteArrayKey): RateLimitResult {
        val l = limiter ?: return RateLimitResult.Allowed
        return if (l.tryAcquire(key)) {
            RateLimitResult.Allowed
        } else {
            RateLimitResult.Limited(scope, key.toString())
        }
    }

    // ── Cleanup ───────────────────────────────────────────────────

    /**
     * Sweep all owned rate limiters, evicting keys with no recent activity.
     * Returns the total number of dormant keys evicted across all limiters.
     * Call periodically from state-management paths.
     */
    fun sweepDormant(): Int {
        var total = 0
        sendLimiter?.let { total += it.sweepDormant() }
        broadcastLimiter?.let { total += it.sweepDormant() }
        handshakeLimiter?.let { total += it.sweepDormant() }
        nackLimiter?.let { total += it.sweepDormant() }
        neighborAggregateLimiter?.let { total += it.sweepDormant() }
        senderNeighborLimiter?.let { total += it.sweepDormant() }
        return total
    }

    companion object {
        val BROADCAST_KEY = ByteArrayKey("broadcast".encodeToByteArray())
    }
}
