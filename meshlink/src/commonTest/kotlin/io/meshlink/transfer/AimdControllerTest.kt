package io.meshlink.transfer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AimdControllerTest {

    @Test
    fun initialWindowAndGrowOnCleanRounds() {
        val aimd = AimdController()

        assertEquals(1, aimd.window)

        // window=1: each ACK completes a window, so 4 ACKs → 4 cleanRounds → window grows
        repeat(3) { aimd.onAck() }
        assertEquals(1, aimd.window)

        aimd.onAck()
        assertEquals(3, aimd.window)

        // window=3: need 3 ACKs per cleanRound, 4×3=12 ACKs for 4 cleanRounds → grow again
        repeat(12) { aimd.onAck() }
        assertEquals(5, aimd.window)
    }

    @Test
    fun halveOnConsecutiveTimeoutsAndResetOnReconnect() {
        val aimd = AimdController()

        // Grow window to 5: 4 ACKs (window=1→3), then 12 ACKs (window=3→5)
        repeat(4) { aimd.onAck() }   // window=1: 4 cleanRounds → window=3
        repeat(12) { aimd.onAck() }  // window=3: 4 cleanRounds → window=5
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

        // Grow window: window=4, need 4×4=16 ACKs per growth step (4 cleanRounds)
        repeat(16) { aimd.onAck() }  // 4 cleanRounds → window=6
        repeat(24) { aimd.onAck() }  // 4 cleanRounds at window=6 → window=8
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
        // window=2: need 2 ACKs per cleanRound, 4×2=8 ACKs for 4 cleanRounds
        repeat(8) { aimd.onAck() }  // window=2: 4 cleanRounds → window=4
        assertEquals(4, aimd.window)
        repeat(16) { aimd.onAck() } // window=4: 4 cleanRounds → window=6
        assertEquals(6, aimd.window)
        repeat(24) { aimd.onAck() } // window=6: 4 cleanRounds → window=8
        assertEquals(8, aimd.window)
        repeat(32) { aimd.onAck() } // window=8: 4 cleanRounds, but capped at max=8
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
        repeat(20) { aimd.onAck() } // window=5: 4 cleanRounds → window=7
        repeat(28) { aimd.onAck() } // window=7: 4 cleanRounds → window=8 (capped)
        assertEquals(8, aimd.window)
        aimd.onReconnect()
        assertEquals(5, aimd.window) // reset to initial (within range)
    }
}
