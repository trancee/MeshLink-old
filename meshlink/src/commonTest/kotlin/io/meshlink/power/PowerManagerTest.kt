package io.meshlink.power

import kotlin.test.Test
import kotlin.test.assertEquals

class PowerManagerTest {

    @Test
    fun chargingOverridesToPerformance() {
        var time = 0L
        val manager = PowerManager(clock = { time })

        // Transition to BALANCED first
        manager.updateBattery(75, isCharging = false)
        time = 31_000L
        manager.updateBattery(75, isCharging = false)
        assertEquals(PowerMode.BALANCED, manager.currentMode)

        // Plug in charger → immediate PERFORMANCE
        val result = manager.updateBattery(75, isCharging = true)
        assertEquals(PowerMode.PERFORMANCE, (result as ModeChangeResult.Changed).newMode)
        assertEquals(PowerProfile.PERFORMANCE, manager.profile)
    }

    @Test
    fun customPowerModeOverrideIgnoresBattery() {
        val manager = PowerManager()

        val result = manager.setCustomPowerMode(PowerMode.POWER_SAVER)
        assertEquals(PowerMode.POWER_SAVER, (result as ModeChangeResult.Changed).newMode)
        assertEquals(PowerProfile.POWER_SAVER, manager.profile)

        // Battery update should be ignored while custom mode is set
        val unchanged = manager.updateBattery(100, isCharging = false)
        assertEquals(ModeChangeResult.Unchanged, unchanged)
        assertEquals(PowerMode.POWER_SAVER, manager.currentMode)

        // Clear custom mode
        manager.setCustomPowerMode(null)
        // Now battery update should work (battery 100% → stay PERFORMANCE after null reset)
    }

    @Test
    fun shedMemoryPressureReturnsCorrectTieredActions() {
        val manager = PowerManager()

        // Below threshold → no shedding
        val noShed = manager.shedMemoryPressure(40, inboundCount = 5, dedupSize = 100, peerCount = 3)
        assertEquals(emptyList(), noShed)

        // Moderate (50-69%) → tier 1 only (relay buffers)
        val moderate = manager.shedMemoryPressure(55, inboundCount = 5, dedupSize = 100, peerCount = 3)
        assertEquals(1, moderate.size)
        assertEquals(ShedAction.RELAY_BUFFERS_CLEARED, moderate[0].action)

        // High (70-89%) → tiers 1+2
        val high = manager.shedMemoryPressure(75, inboundCount = 5, dedupSize = 100, peerCount = 3)
        assertEquals(2, high.size)
        assertEquals(ShedAction.DEDUP_TRIMMED, high[1].action)

        // Critical (90+%) → all 3 tiers
        val critical = manager.shedMemoryPressure(95, inboundCount = 5, dedupSize = 100, peerCount = 3)
        assertEquals(3, critical.size)
        assertEquals(ShedAction.CONNECTIONS_DROPPED, critical[2].action)
    }
}
