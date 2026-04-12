package io.meshlink.power

import io.meshlink.util.currentTimeMillis

/**
 * Unified power management — owns mode transitions, operating profiles,
 * and memory-pressure shedding behind a small interface.
 *
 * Hides: hysteresis engine, dead-zone logic, mode→profile mapping,
 * pressure thresholds, and tiered shedding strategy. Callers interact
 * with [currentMode], [profile], and three methods.
 *
 * Replaces the shallow `PowerCoordinator` → `PowerModeEngine` →
 * `PowerProfile.forMode()` → `TieredShedder` call chain with a single
 * deep module (Ousterhout, "A Philosophy of Software Design").
 */
class PowerManager(
    thresholds: List<Int> = listOf(80, 30),
    hysteresisMillis: Long = 30_000L,
    private val clock: () -> Long = { currentTimeMillis() },
) {
    private val engine = PowerModeEngine(
        hysteresisMillis = hysteresisMillis,
        thresholds = thresholds,
        clock = clock,
    )
    private var _currentMode: PowerMode = PowerMode.PERFORMANCE
    private var _customPowerMode: PowerMode? = null

    /** Current effective power mode. */
    val currentMode: PowerMode get() = _currentMode

    /** Operating profile for the current mode (always in sync). */
    val profile: PowerProfile get() = PowerProfile.forMode(_currentMode)

    /**
     * Override automatic power mode. Pass a [PowerMode] to lock the mode,
     * or `null` to resume battery-based transitions.
     */
    fun setCustomPowerMode(mode: PowerMode?): ModeChangeResult {
        _customPowerMode = mode
        val oldMode = _currentMode
        if (mode != null) {
            _currentMode = mode
        }
        return if (_currentMode != oldMode) {
            ModeChangeResult.Changed(oldMode, _currentMode)
        } else {
            ModeChangeResult.Unchanged
        }
    }

    /**
     * Report battery status. Transitions the power mode according to
     * thresholds with hysteresis (downward transitions are delayed).
     */
    fun updateBattery(batteryPercent: Int, isCharging: Boolean): ModeChangeResult {
        if (_customPowerMode != null) return ModeChangeResult.Unchanged
        val oldMode = _currentMode
        _currentMode = engine.update(batteryPercent, isCharging)
        return if (_currentMode != oldMode) {
            ModeChangeResult.Changed(oldMode, _currentMode)
        } else {
            ModeChangeResult.Unchanged
        }
    }

    /**
     * Evaluate memory pressure and return tiered shedding actions.
     *
     * Returns an empty list when [bufferUtilPercent] is below the moderate
     * threshold (50%). Otherwise returns progressively aggressive actions:
     * tier 1 (relay buffers), tier 2 (+ dedup trim), tier 3 (+ connections).
     */
    fun shedMemoryPressure(
        bufferUtilPercent: Int,
        inboundCount: Int,
        dedupSize: Int,
        peerCount: Int,
    ): List<ShedResult> {
        val level = when {
            bufferUtilPercent >= 90 -> MemoryPressure.CRITICAL
            bufferUtilPercent >= 70 -> MemoryPressure.HIGH
            bufferUtilPercent >= 50 -> MemoryPressure.MODERATE
            else -> return emptyList()
        }
        return TieredShedder(
            relayBufferCount = inboundCount,
            dedupEntries = dedupSize,
            connectionCount = peerCount,
        ).shed(level)
    }

    /**
     * Whether buffer utilization is high enough to emit a pressure warning.
     */
    fun shouldWarnBufferPressure(usedBytes: Long, capacity: Long): Boolean {
        if (capacity <= 0) return false
        return (usedBytes * 100 / capacity) >= 80
    }
}
