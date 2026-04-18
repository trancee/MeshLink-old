package io.meshlink.transfer

internal class AimdController(
    private val initialWindow: Int = 1,
    private val minWindow: Int = 1,
    private val maxWindow: Int = Int.MAX_VALUE,
) {
    var window: Int = initialWindow.coerceIn(minWindow, maxWindow)
        private set

    private var cleanRounds: Int = 0
    private var acksInCurrentWindow: Int = 0
    private var consecutiveTimeouts: Int = 0

    fun onAck() {
        consecutiveTimeouts = 0
        acksInCurrentWindow++
        if (acksInCurrentWindow >= window) {
            acksInCurrentWindow = 0
            cleanRounds++
        }
        if (cleanRounds >= 4) {
            window = (window + 2).coerceAtMost(maxWindow)
            cleanRounds = 0
        }
    }

    fun onTimeout() {
        cleanRounds = 0
        acksInCurrentWindow = 0
        consecutiveTimeouts++
        if (consecutiveTimeouts >= 2) {
            window = (window / 2).coerceAtLeast(minWindow)
            consecutiveTimeouts = 0
        }
    }

    fun onReconnect() {
        window = initialWindow.coerceIn(minWindow, maxWindow)
        cleanRounds = 0
        acksInCurrentWindow = 0
        consecutiveTimeouts = 0
    }
}
