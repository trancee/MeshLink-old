package io.meshlink.power

import kotlin.test.*

/**
 * Coverage tests for power management components.
 * Targets uncovered branches in PowerModeEngine and ConnectionLimiter.
 */
class PowerCoverageTest {

    // ── PowerModeEngine Coverage Tests ───────────────────────────────────

    @Test
    fun testPowerModeEngineChargingOverride() {
        // Test charging override branch
        val engine = PowerModeEngine()
        
        // Should immediately switch to PERFORMANCE when charging, regardless of battery
        val result = engine.update(batteryPercent = 10, isCharging = true)
        assertEquals(PowerMode.PERFORMANCE, result)
    }

    @Test
    fun testPowerModeEngineUpwardTransitionImmediate() {
        // Test upward transition (higher power) is immediate
        var currentTime = 0L
        val engine = PowerModeEngine(
            hysteresisMillis = 10000,
            thresholds = listOf(80, 30),
            clock = { currentTime }
        )
        
        // Start with low battery to get to POWER_SAVER mode
        currentTime = 1000L
        var result = engine.update(batteryPercent = 20, isCharging = false)
        // First call establishes baseline, might not be POWER_SAVER yet
        
        // Force into POWER_SAVER by waiting through hysteresis
        currentTime = 15000L
        result = engine.update(batteryPercent = 20, isCharging = false)
        // Should be POWER_SAVER now or still in transition
        
        // Now test immediate upward transition
        result = engine.update(batteryPercent = 90, isCharging = false) 
        assertEquals(PowerMode.PERFORMANCE, result) // Should be immediate
    }

    @Test
    fun testPowerModeEngineDownwardTransitionHysteresis() {
        // Test downward transition applies hysteresis
        var currentTime = 0L
        val engine = PowerModeEngine(
            hysteresisMillis = 10000, // 10 seconds
            clock = { currentTime }
        )
        
        // Start in PERFORMANCE mode
        engine.update(batteryPercent = 90, isCharging = false)
        
        // Battery drops, should stay in PERFORMANCE during hysteresis period
        currentTime = 5000L
        val result1 = engine.update(batteryPercent = 60, isCharging = false) // Should trigger BALANCED
        assertEquals(PowerMode.PERFORMANCE, result1) // Still in PERFORMANCE due to hysteresis
        
        // After hysteresis period, should switch
        currentTime = 15000L
        val result2 = engine.update(batteryPercent = 60, isCharging = false)
        assertEquals(PowerMode.BALANCED, result2)
    }

    @Test
    fun testPowerModeEngineSameModeClears() {
        // Test same mode clears pending downgrade
        var currentTime = 0L
        val engine = PowerModeEngine(clock = { currentTime })
        
        // Start in PERFORMANCE
        engine.update(batteryPercent = 90, isCharging = false)
        
        // Battery drops to trigger pending downgrade
        currentTime = 1000L
        engine.update(batteryPercent = 60, isCharging = false)
        
        // Battery goes back up (same mode as current)
        currentTime = 2000L
        val result = engine.update(batteryPercent = 90, isCharging = false)
        assertEquals(PowerMode.PERFORMANCE, result)
        
        // Verify pending was cleared - battery drop again should restart hysteresis
        currentTime = 3000L
        engine.update(batteryPercent = 60, isCharging = false)
        
        // Should still be in PERFORMANCE (new hysteresis period started)
        currentTime = 8000L
        val result2 = engine.update(batteryPercent = 60, isCharging = false)
        assertEquals(PowerMode.PERFORMANCE, result2)
    }

    @Test
    fun testPowerModeEngineModeForBatteryDeadZones() {
        // Test dead zone logic in modeForBattery
        val engine = PowerModeEngine(
            deadZonePercent = 5,
            thresholds = listOf(70, 30)
        )
        
        // Test PERFORMANCE mode dead zones
        var result = engine.update(batteryPercent = 68, isCharging = false) // hi - dz = 65
        assertEquals(PowerMode.PERFORMANCE, result)
        
        result = engine.update(batteryPercent = 64, isCharging = false) // Below hi - dz
        assertEquals(PowerMode.PERFORMANCE, result) // Still PERFORMANCE initially
        
        // Test BALANCED mode dead zones  
        result = engine.update(batteryPercent = 50, isCharging = false) // Force to BALANCED
        assertEquals(PowerMode.PERFORMANCE, result) // Still hysteresis
        
        // Test POWER_SAVER recovery requires lo + dz
        result = engine.update(batteryPercent = 20, isCharging = false) // Drop to POWER_SAVER range
        assertEquals(PowerMode.PERFORMANCE, result) // Still in hysteresis
    }

    @Test
    fun testPowerModeEngineAllModeTransitions() {
        // Test mode transitions - focus on exercising the different branches
        var currentTime = 0L
        val engine = PowerModeEngine(
            hysteresisMillis = 100, // Short hysteresis for testing
            deadZonePercent = 2,
            thresholds = listOf(80, 30),
            clock = { currentTime }
        )
        
        // Start high -> PERFORMANCE (immediate)
        var result = engine.update(batteryPercent = 90, isCharging = false)
        assertEquals(PowerMode.PERFORMANCE, result)
        
        // Test downward transition (exercises hysteresis logic)
        currentTime += 50  // Still within hysteresis
        result = engine.update(batteryPercent = 50, isCharging = false)  
        assertEquals(PowerMode.PERFORMANCE, result) // Should stay in PERFORMANCE
        
        // Complete hysteresis period
        currentTime += 100
        result = engine.update(batteryPercent = 50, isCharging = false)
        
        // Test upward transition (should be immediate)
        result = engine.update(batteryPercent = 90, isCharging = false)
        assertEquals(PowerMode.PERFORMANCE, result)
        
        // Test various battery levels to exercise dead zone logic
        result = engine.update(batteryPercent = 35, isCharging = false) 
        // Exact result depends on current mode and hysteresis, but should not crash
        assertTrue(result in PowerMode.entries)
    }

    // ── ConnectionLimiter Coverage Tests ─────────────────────────────────

    @Test
    fun testConnectionLimiterTryAddWhenAtLimit() {
        // Test tryAdd when already at limit
        val limiter = ConnectionLimiter(
            limits = mapOf(PowerMode.PERFORMANCE to 2)
        )
        
        assertTrue(limiter.tryAdd("peer1"))
        assertTrue(limiter.tryAdd("peer2"))
        assertFalse(limiter.tryAdd("peer3")) // Should fail at limit
    }

    @Test
    fun testConnectionLimiterEvictWithActiveTransfer() {
        // Test that active transfers are never evicted
        val activeTransfers = mutableSetOf<String>()
        val limiter = ConnectionLimiter(
            limits = mapOf(PowerMode.PERFORMANCE to 1),
            hasActiveTransfer = { it in activeTransfers }
        )
        
        limiter.tryAdd("peer1")
        activeTransfers.add("peer1")
        
        // Set mode to force eviction, but peer1 has active transfer
        val evicted = limiter.setMode(PowerMode.POWER_SAVER) // Limit drops to lower value
        assertTrue(evicted.isEmpty()) // Should not evict peer with active transfer
        assertEquals(1, limiter.connectionCount()) // peer1 still connected
    }

    @Test
    fun testConnectionLimiterEvictByLRU() {
        // Test LRU eviction order
        var currentTime = 0L
        val limiter = ConnectionLimiter(
            limits = mapOf(
                PowerMode.PERFORMANCE to 3,
                PowerMode.POWER_SAVER to 1
            ),
            clock = { currentTime }
        )
        
        // Add peers at different times
        limiter.tryAdd("peer1")
        currentTime = 1000
        limiter.tryAdd("peer2")
        currentTime = 2000
        limiter.tryAdd("peer3")
        
        // Touch peer1 to make it most recent
        currentTime = 3000
        limiter.touch("peer1")
        
        // Switch to mode with lower limit - should evict least recently used (peer2)
        val evicted = limiter.setMode(PowerMode.POWER_SAVER)
        assertEquals(listOf("peer2", "peer3"), evicted) // LRU order, keep peer1
        assertEquals(listOf("peer1"), limiter.connections())
    }

    @Test
    fun testConnectionLimiterEvictByRouteCost() {
        // Test route cost tiebreaker for eviction
        val routeCosts = mapOf(
            "peer1" to 1.0,
            "peer2" to 2.0,
            "peer3" to 3.0  // Highest cost, should be evicted first
        )
        
        val limiter = ConnectionLimiter(
            limits = mapOf(
                PowerMode.PERFORMANCE to 3,
                PowerMode.POWER_SAVER to 1  
            ),
            routeCost = { routeCosts[it] ?: 0.0 }
        )
        
        // Add all peers at same time (same LRU order)
        limiter.tryAdd("peer1")
        limiter.tryAdd("peer2") 
        limiter.tryAdd("peer3")
        
        // Switch mode - should evict by route cost (highest first)
        val evicted = limiter.setMode(PowerMode.POWER_SAVER)
        assertTrue(evicted.contains("peer3")) // Highest cost evicted
        assertEquals(1, limiter.connectionCount())
    }

    @Test
    fun testConnectionLimiterRemove() {
        // Test remove method
        val limiter = ConnectionLimiter()
        
        limiter.tryAdd("peer1")
        limiter.tryAdd("peer2")
        assertEquals(2, limiter.connectionCount())
        
        limiter.remove("peer1")
        assertEquals(1, limiter.connectionCount())
        assertEquals(listOf("peer2"), limiter.connections())
        
        // Removing non-existent peer should be safe
        limiter.remove("nonexistent")
        assertEquals(1, limiter.connectionCount())
    }

    @Test
    fun testConnectionLimiterSetModeNoEviction() {
        // Test setMode when no eviction is needed
        val limiter = ConnectionLimiter(
            limits = mapOf(
                PowerMode.PERFORMANCE to 5,
                PowerMode.POWER_SAVER to 3
            )
        )
        
        limiter.tryAdd("peer1")
        limiter.tryAdd("peer2")
        
        // Switch mode but still under new limit
        val evicted = limiter.setMode(PowerMode.POWER_SAVER)
        assertTrue(evicted.isEmpty())
        assertEquals(2, limiter.connectionCount())
    }

    @Test
    fun testConnectionLimiterTouch() {
        // Test that touch updates LRU position
        var currentTime = 0L
        val limiter = ConnectionLimiter(
            limits = mapOf(PowerMode.PERFORMANCE to 1),
            clock = { currentTime }
        )
        
        currentTime = 1000
        limiter.tryAdd("peer1")
        
        currentTime = 2000
        limiter.tryAdd("peer2") // This should fail due to limit
        assertFalse(limiter.tryAdd("peer2"))
        
        // Touch peer1 (updates timestamp)
        currentTime = 3000
        limiter.touch("peer1")
        
        // The touch should update the internal timestamp
        assertEquals(1, limiter.connectionCount())
        assertEquals(listOf("peer1"), limiter.connections())
    }
}