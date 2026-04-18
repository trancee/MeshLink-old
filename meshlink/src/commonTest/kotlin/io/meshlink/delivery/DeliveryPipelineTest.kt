package io.meshlink.delivery

import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.DeliveryOutcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class DeliveryPipelineTest {

    private fun key(s: String) = ByteArrayKey(s.encodeToByteArray())

    private fun pipeline(
        clock: () -> Long = { 0L },
        tombstoneWindowMillis: Long = 120_000L,
    ) = DeliveryPipeline(
        clock = clock,
        tombstoneWindowMillis = tombstoneWindowMillis,
        diagnosticSink = DiagnosticSink(clock = clock),
    )

    // ── 1. ACK processing ─────────────────────────────────────────

    @Test
    fun confirmDeliveryAfterRegister() = runTest {
        val dp = pipeline()
        dp.registerOutbound(this, key("msg1"), deadlineMillis = 0)
        val result = dp.processAck(key("msg1"))
        assertIs<AckResult.Confirmed>(result)
        assertEquals(key("msg1"), result.messageId)
    }

    @Test
    fun duplicateAckIsLate() = runTest {
        val dp = pipeline()
        dp.registerOutbound(this, key("msg1"), deadlineMillis = 0)
        dp.processAck(key("msg1")) // first ACK
        val result = dp.processAck(key("msg1")) // second ACK
        assertIs<AckResult.Late>(result)
    }

    @Test
    fun ackForUnregisteredMessageIsConfirmed() = runTest {
        val dp = pipeline()
        // External/untracked ACK — should still confirm (for relay ACKs)
        val result = dp.processAck(key("external"))
        assertIs<AckResult.Confirmed>(result)
    }

    @Test
    fun ackWithReversePathReturnsRelayResult() = runTest {
        val dp = pipeline()
        val relaySource = byteArrayOf(1, 2, 3)
        dp.recordReversePath(key("msg1"), relaySource)
        val result = dp.processAck(key("msg1"))
        assertIs<AckResult.ConfirmedAndRelay>(result)
        assertTrue(relaySource.contentEquals(result.relayTo))
    }

    // ── 2. Failure recording ──────────────────────────────────────

    @Test
    fun recordFailureForTrackedMessage() = runTest {
        val dp = pipeline()
        dp.registerOutbound(this, key("msg1"), deadlineMillis = 0)
        assertTrue(dp.recordFailure(key("msg1"), DeliveryOutcome.FAILED_ACK_TIMEOUT))
        // After failure, ACK should be late (tombstoned)
        val result = dp.processAck(key("msg1"))
        assertIs<AckResult.Late>(result)
    }

    @Test
    fun recordFailureForUnknownReturnsFalse() {
        val dp = pipeline()
        assertFalse(dp.recordFailure(key("unknown"), DeliveryOutcome.FAILED_ACK_TIMEOUT))
    }

    // ── 3. Replay guard ───────────────────────────────────────────

    @Test
    fun replayGuardAcceptsNewCounter() {
        val dp = pipeline()
        assertTrue(dp.checkReplay(key("origin1"), 1u))
        assertTrue(dp.checkReplay(key("origin1"), 2u))
    }

    @Test
    fun replayGuardRejectsReplayedCounter() {
        val dp = pipeline()
        dp.checkReplay(key("origin1"), 5u)
        assertFalse(dp.checkReplay(key("origin1"), 5u))
    }

    @Test
    fun replayGuardAllowsZeroCounter() {
        val dp = pipeline()
        // Counter 0 means unprotected/legacy — always allowed
        assertTrue(dp.checkReplay(key("origin1"), 0u))
        assertTrue(dp.checkReplay(key("origin1"), 0u))
    }

    // ── 4. Inbound rate limiting ──────────────────────────────────

    @Test
    fun inboundRateAllowsUnderLimit() {
        val dp = pipeline()
        assertTrue(dp.checkInboundRate(key("sender1"), 3))
        assertTrue(dp.checkInboundRate(key("sender1"), 3))
        assertTrue(dp.checkInboundRate(key("sender1"), 3))
    }

    @Test
    fun inboundRateRejectsOverLimit() {
        val dp = pipeline()
        dp.checkInboundRate(key("sender1"), 2)
        dp.checkInboundRate(key("sender1"), 2)
        assertFalse(dp.checkInboundRate(key("sender1"), 2))
    }

    @Test
    fun inboundRateDisabledWhenZero() {
        val dp = pipeline()
        // limitPerMinute = 0 means disabled — always allow
        assertTrue(dp.checkInboundRate(key("sender1"), 0))
    }

    @Test
    fun inboundRateSlidingWindowExpires() {
        var now = 0L
        val dp = pipeline(clock = { now })
        dp.checkInboundRate(key("sender1"), 1)
        // After 60s window, the old timestamp expires
        now = 61_000L
        assertTrue(dp.checkInboundRate(key("sender1"), 1))
    }

    // ── 5. Store-and-forward ──────────────────────────────────────

    @Test
    fun bufferAndFlushPendingMessages() {
        val dp = pipeline()
        val result = dp.bufferPending(key("peer1"), byteArrayOf(1), byteArrayOf(10, 20), byteArrayOf(0, 1), 10)
        assertIs<BufferResult.Buffered>(result)
        assertEquals(1, dp.pendingCount)

        val flushed = dp.flushPending(key("peer1"), ttlMillis = 0)
        assertEquals(1, flushed.size)
        assertTrue(byteArrayOf(10, 20).contentEquals(flushed[0].payload))
        assertEquals(0, dp.pendingCount)
    }

    @Test
    fun bufferEvictsOldestWhenOverCapacity() {
        val dp = pipeline()
        dp.bufferPending(key("peer1"), byteArrayOf(1), byteArrayOf(1), byteArrayOf(0, 1), 2)
        dp.bufferPending(key("peer1"), byteArrayOf(1), byteArrayOf(2), byteArrayOf(0, 2), 2)
        val result = dp.bufferPending(key("peer1"), byteArrayOf(1), byteArrayOf(3), byteArrayOf(0, 3), 2)
        assertIs<BufferResult.Evicted>(result)
        assertEquals(2, dp.pendingCount)
        // Flush and verify oldest was evicted
        val flushed = dp.flushPending(key("peer1"), ttlMillis = 0)
        assertEquals(2, flushed.size)
        assertTrue(byteArrayOf(2).contentEquals(flushed[0].payload))
    }

    @Test
    fun flushPendingRespectsttl() {
        var now = 0L
        val dp = pipeline(clock = { now })
        dp.bufferPending(key("peer1"), byteArrayOf(1), byteArrayOf(10), byteArrayOf(0, 1), 10)
        now = 5000L
        dp.bufferPending(key("peer1"), byteArrayOf(1), byteArrayOf(20), byteArrayOf(0, 2), 10)
        now = 6000L
        // TTL 5500ms: first message (age 6000ms) expired, second (age 1000ms) still valid
        val flushed = dp.flushPending(key("peer1"), ttlMillis = 5500L)
        assertEquals(1, flushed.size)
        assertTrue(byteArrayOf(20).contentEquals(flushed[0].payload))
    }

    @Test
    fun sweepExpiredPendingMessages() {
        var now = 0L
        val dp = pipeline(clock = { now })
        dp.bufferPending(key("peer1"), byteArrayOf(1), byteArrayOf(10), byteArrayOf(0, 1), 10)
        dp.bufferPending(key("peer2"), byteArrayOf(2), byteArrayOf(20), byteArrayOf(0, 2), 10)
        now = 10_000L
        val expired = dp.sweepExpiredPending(ttlMillis = 5000L)
        assertEquals(2, expired.size)
        assertEquals(0, dp.pendingCount)
        // Verify original message IDs are returned
        assertTrue(byteArrayOf(0, 1).contentEquals(expired[0].messageId))
        assertTrue(byteArrayOf(0, 2).contentEquals(expired[1].messageId))
    }

    // ── 6. Deadline timer integration ─────────────────────────────

    @Test
    fun deadlineTimerFiresOnTimeout() = runTest {
        var timedOut = false
        val dp = DeliveryPipeline(
            clock = { testScheduler.currentTime },
            diagnosticSink = DiagnosticSink(clock = { testScheduler.currentTime }),
        )
        dp.registerOutbound(this, key("msg1"), deadlineMillis = 1000L) { timedOut = true }
        advanceTimeBy(1001L)
        assertTrue(timedOut)
    }

    @Test
    fun cancelDeadlinePreventsTimeout() = runTest {
        var timedOut = false
        val dp = DeliveryPipeline(
            clock = { testScheduler.currentTime },
            diagnosticSink = DiagnosticSink(clock = { testScheduler.currentTime }),
        )
        dp.registerOutbound(this, key("msg1"), deadlineMillis = 1000L) { timedOut = true }
        dp.cancelDeadline(key("msg1"))
        advanceTimeBy(2000L)
        assertFalse(timedOut)
    }

    // ── 7. Clear ──────────────────────────────────────────────────

    @Test
    fun processAckOnAlreadyResolvedStateReturnsTombstonedLate() = runTest {
        val dp = pipeline()
        dp.registerOutbound(this, key("msg1"), deadlineMillis = 0)

        // First ACK resolves the state to RESOLVED and adds a tombstone
        dp.processAck(key("msg1"))

        // Second ACK: key is tombstoned — isTombstoned returns true → AckResult.Late
        val result = dp.processAck(key("msg1"))
        assertIs<AckResult.Late>(result)
    }

    @Test
    fun processAckOnResolvedButNotTombstonedReturnsLate() = runTest {
        val dp = pipeline()
        dp.registerOutbound(this, key("msg2"), deadlineMillis = 0)

        // Resolve the state via recordFailure (adds tombstone too)
        dp.recordFailure(key("msg2"), DeliveryOutcome.FAILED_ACK_TIMEOUT)

        // ACK after failure: tombstoned → Late
        val result = dp.processAck(key("msg2"))
        assertIs<AckResult.Late>(result)
    }

    @Test
    fun deadlineTimerInvokesOnTimeoutCallback() = runTest {
        val expiredKeys = mutableListOf<ByteArrayKey>()
        val dp = DeliveryPipeline(
            clock = { testScheduler.currentTime },
            diagnosticSink = DiagnosticSink(clock = { testScheduler.currentTime }),
        )
        dp.registerOutbound(this, key("msg3"), deadlineMillis = 500L) { expiredKey ->
            expiredKeys.add(expiredKey)
        }
        advanceTimeBy(501L)

        assertEquals(1, expiredKeys.size, "onTimeout callback should be invoked once")
        assertEquals(key("msg3"), expiredKeys[0])
    }

    @Test
    fun deadlineTimerCallbackNotInvokedWhenAlreadyResolved() = runTest {
        var callbackCount = 0
        val dp = DeliveryPipeline(
            clock = { testScheduler.currentTime },
            diagnosticSink = DiagnosticSink(clock = { testScheduler.currentTime }),
        )
        dp.registerOutbound(this, key("msg4"), deadlineMillis = 500L) { callbackCount++ }

        // Resolve before deadline fires — recordOutcome will return null in the timer body
        dp.processAck(key("msg4"))

        advanceTimeBy(501L)
        // The timer fires but recordOutcome returns null (already resolved) so
        // onTimeout is NOT invoked
        assertEquals(0, callbackCount, "onTimeout should not fire for already-resolved message")
    }

    @Test
    fun registerOutboundSecondTimeIsNoOpForDeadlineTimer() = runTest {
        var callbackCount = 0
        val dp = DeliveryPipeline(
            clock = { testScheduler.currentTime },
            diagnosticSink = DiagnosticSink(clock = { testScheduler.currentTime }),
        )
        dp.registerOutbound(this, key("msg5"), deadlineMillis = 500L) { callbackCount++ }
        // Second registration for same key: startDeadlineTimer has the guard
        // `if (deadlineTimers.containsKey(messageKey)) return` — the second call is a no-op
        dp.registerOutbound(this, key("msg5"), deadlineMillis = 500L) { callbackCount++ }

        advanceTimeBy(501L)
        // Only the first timer fires, callback called once
        assertEquals(1, callbackCount, "Only the first deadline timer should fire")
    }

    @Test
    fun clearResetsAllState() = runTest {
        val dp = pipeline()
        dp.registerOutbound(this, key("msg1"), deadlineMillis = 0)
        dp.recordReversePath(key("msg2"), byteArrayOf(1))
        dp.checkReplay(key("origin1"), 5u)
        dp.checkInboundRate(key("sender1"), 10)
        dp.bufferPending(key("peer1"), byteArrayOf(1), byteArrayOf(10), byteArrayOf(0, 1), 10)

        dp.clear()

        assertEquals(0, dp.pendingCount)
        // Replay guard cleared — same counter now accepted
        assertTrue(dp.checkReplay(key("origin1"), 5u))
        // Reverse path cleared
        val result = dp.processAck(key("msg2"))
        // Should be Confirmed (not ConfirmedAndRelay) since reverse path was cleared
        assertIs<AckResult.Confirmed>(result)
    }

    // --- Coverage: checkReplay counter=0 early return, tombstone expiry, processAck after tombstone ---

    @Test
    fun checkReplayWithCounterZeroAlwaysPasses() {
        val dp = pipeline()
        val origin = key("origin1")
        // counter=0 should always return true (early return branch)
        assertTrue(dp.checkReplay(origin, 0uL))
        assertTrue(dp.checkReplay(origin, 0uL))
        // Non-zero counter should also pass on first use
        assertTrue(dp.checkReplay(origin, 1uL))
    }

    @Test
    fun checkReplayEvictsOldestAtCapacity() {
        val dp = DeliveryPipeline(
            clock = { 0L },
            diagnosticSink = DiagnosticSink(),
            replayGuardMaxEntries = 3,
        )
        // Fill to capacity with 3 origins
        assertTrue(dp.checkReplay(key("a"), 1uL))
        assertTrue(dp.checkReplay(key("b"), 1uL))
        assertTrue(dp.checkReplay(key("c"), 1uL))
        // Adding a 4th should evict the oldest ("a")
        assertTrue(dp.checkReplay(key("d"), 1uL))
        // "a" was evicted so counter 1 is accepted again as fresh
        assertTrue(dp.checkReplay(key("a"), 1uL))
    }

    @Test
    fun processAckWithinTombstoneWindowIsLate() = runTest {
        var now = 0L
        val dp = pipeline(clock = { now }, tombstoneWindowMillis = 100L)
        dp.registerOutbound(this, key("msg1"), deadlineMillis = 0)
        dp.recordFailure(key("msg1"), DeliveryOutcome.FAILED_ACK_TIMEOUT)

        // Within tombstone window: ACK should be Late (tombstone hit)
        val lateResult = dp.processAck(key("msg1"))
        assertIs<AckResult.Late>(lateResult)

        // After tombstone window expires, the tombstone entry is cleaned up
        // but the delivery state is still RESOLVED -> Late again (already-resolved path)
        now = 200L
        val result = dp.processAck(key("msg1"))
        assertIs<AckResult.Late>(result)
    }
}
