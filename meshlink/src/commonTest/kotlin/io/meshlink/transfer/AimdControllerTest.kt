package io.meshlink.transfer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AimdControllerTest {

    @Test
    fun initialWindowAndGrowOnCleanRounds() {
        val aimd = AimdController()

        assertEquals(1, aimd.window)

        repeat(3) { aimd.onAck() }
        assertEquals(1, aimd.window)

        aimd.onAck()
        assertEquals(3, aimd.window)

        repeat(4) { aimd.onAck() }
        assertEquals(5, aimd.window)
    }

    @Test
    fun halveOnConsecutiveTimeoutsAndResetOnReconnect() {
        val aimd = AimdController()

        // Grow window to 5
        repeat(8) { aimd.onAck() }
        assertEquals(5, aimd.window)

        // Single timeout: no halve yet (need 2 consecutive)
        aimd.onTimeout()
        assertEquals(5, aimd.window)

        // An ACK resets the timeout streak
        aimd.onAck()
        aimd.onTimeout()
        assertEquals(5, aimd.window) // still no halve — streak was reset

        // Two consecutive timeouts → halve
        aimd.onTimeout()
        assertEquals(2, aimd.window) // 5/2 = 2 (floor, min 1)

        // Two more consecutive timeouts → halve again
        aimd.onTimeout()
        aimd.onTimeout()
        assertEquals(1, aimd.window) // 2/2 = 1 (min 1)

        // Two more → stays at 1 (floor)
        aimd.onTimeout()
        aimd.onTimeout()
        assertEquals(1, aimd.window)

        // Reconnect resets to initial
        aimd.onReconnect()
        assertEquals(1, aimd.window)

        // Grow again to prove reset works
        repeat(4) { aimd.onAck() }
        assertEquals(3, aimd.window)

        aimd.onReconnect()
        assertEquals(1, aimd.window)
    }

    // --- Batch 11 Cycle 5: onReconnect with custom initialWindow ---

    @Test
    fun onReconnectResetsToCustomInitialWindow() {
        val aimd = AimdController(initialWindow = 4)
        assertEquals(4, aimd.window)

        // Grow window
        repeat(8) { aimd.onAck() }
        assertEquals(8, aimd.window)

        // Reconnect resets to initial (4), not 1
        aimd.onReconnect()
        assertEquals(4, aimd.window)

        // Double reconnect is safe
        aimd.onReconnect()
        assertEquals(4, aimd.window)
    }

    // --- Batch 13 Cycle 5: Window floor never drops below 1 ---

    @Test
    fun windowFloorNeverBelowOne() {
        val aimd = AimdController(initialWindow = 1)

        // Repeatedly timeout — window should stay at 1
        repeat(20) {
            aimd.onTimeout()
            aimd.onTimeout()
            assertTrue(aimd.window >= 1, "Window must never go below 1, was ${aimd.window}")
        }
        assertEquals(1, aimd.window)

        // Even with large window, repeated halving floors at 1
        repeat(4) { aimd.onAck() } // grow to 3
        assertEquals(3, aimd.window)
        aimd.onTimeout(); aimd.onTimeout() // 3/2 = 1
        assertEquals(1, aimd.window)
        aimd.onTimeout(); aimd.onTimeout() // 1/2 = 0 → coerced to 1
        assertEquals(1, aimd.window)
    }

    // --- Window min/max clamping (issue #89) ---

    @Test
    fun windowNeverExceedsMax() {
        val aimd = AimdController(initialWindow = 2, minWindow = 2, maxWindow = 8)
        assertEquals(2, aimd.window)

        // Grow: 2 → 4 → 6 → 8 → 8 (capped)
        repeat(4) { aimd.onAck() } // → 4
        assertEquals(4, aimd.window)
        repeat(4) { aimd.onAck() } // → 6
        assertEquals(6, aimd.window)
        repeat(4) { aimd.onAck() } // → 8
        assertEquals(8, aimd.window)
        repeat(4) { aimd.onAck() } // → 8 (capped at max)
        assertEquals(8, aimd.window)
    }

    @Test
    fun windowNeverDropsBelowMin() {
        val aimd = AimdController(initialWindow = 4, minWindow = 3, maxWindow = 16)
        assertEquals(4, aimd.window)

        // Halve: 4 → 3 (min floor, not 2)
        aimd.onTimeout(); aimd.onTimeout()
        assertEquals(3, aimd.window)

        // Halve again: stays at 3 (floor)
        aimd.onTimeout(); aimd.onTimeout()
        assertEquals(3, aimd.window)
    }

    @Test
    fun initialWindowClampedToMinMax() {
        // initialWindow below min → clamped to min
        val low = AimdController(initialWindow = 1, minWindow = 3, maxWindow = 10)
        assertEquals(3, low.window)

        // initialWindow above max → clamped to max
        val high = AimdController(initialWindow = 50, minWindow = 2, maxWindow = 10)
        assertEquals(10, high.window)
    }

    @Test
    fun onReconnectClampsToMinMax() {
        val aimd = AimdController(initialWindow = 5, minWindow = 3, maxWindow = 8)
        repeat(8) { aimd.onAck() } // grow to max
        assertEquals(8, aimd.window)
        aimd.onReconnect()
        assertEquals(5, aimd.window) // reset to initial (within range)
    }
}
