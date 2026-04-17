package io.meshlink.power

/** Severity level of memory pressure reported to [TieredShedder]. */
internal enum class MemoryPressure { MODERATE, HIGH, CRITICAL }

/** The type of resource shedding action taken. */
internal enum class ShedAction { RELAY_BUFFERS_CLEARED, DEDUP_TRIMMED, CONNECTIONS_DROPPED }

/** A single shedding action and the number of items affected. */
internal data class ShedResult(val action: ShedAction, val count: Int)

/**
 * Tiered memory-pressure shedding strategy.
 *
 * Sheds resources in escalating tiers: relay buffers first (MODERATE),
 * then dedup entries (HIGH), then connections (CRITICAL).
 */
internal class TieredShedder(
    private val relayBufferCount: Int,
    private val dedupEntries: Int,
    private val connectionCount: Int,
) {
    fun shed(level: MemoryPressure): List<ShedResult> = buildList {
        // Tier 1: always shed relay buffers
        add(ShedResult(ShedAction.RELAY_BUFFERS_CLEARED, relayBufferCount))
        if (level == MemoryPressure.MODERATE) return@buildList

        // Tier 2: also trim dedup
        add(ShedResult(ShedAction.DEDUP_TRIMMED, dedupEntries))
        if (level == MemoryPressure.HIGH) return@buildList

        // Tier 3: also drop connections
        add(ShedResult(ShedAction.CONNECTIONS_DROPPED, connectionCount))
    }
}
