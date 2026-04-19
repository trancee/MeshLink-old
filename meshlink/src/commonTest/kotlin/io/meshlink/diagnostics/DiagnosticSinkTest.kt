package io.meshlink.diagnostics

import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DiagnosticSinkTest {

    @Test
    fun emitsEventsWithCorrectFields() {
        var monotonicMillis = 0L
        val sink = DiagnosticSink(bufferCapacity = 3, clock = { monotonicMillis })

        monotonicMillis = 100L
        sink.emit(DiagnosticCode.ROUTE_CHANGED, Severity.INFO, "route to A updated")
        monotonicMillis = 200L
        sink.emit(DiagnosticCode.BUFFER_PRESSURE, Severity.WARN, "buffer at 80%")
        monotonicMillis = 300L
        sink.emit(DiagnosticCode.BLE_STACK_UNRESPONSIVE, Severity.ERROR, "no response 60s")

        val collected = sink.events.replayCache
        assertEquals(3, collected.size)

        assertEquals(DiagnosticCode.ROUTE_CHANGED, collected[0].code)
        assertEquals(Severity.INFO, collected[0].severity)
        assertEquals("route to A updated", collected[0].payload["message"])
        assertEquals(100L, collected[0].monotonicMillis)
        assertEquals(0, collected[0].droppedCount)
    }

    @Test
    fun overflowDropsOldestAndRetainsNewest() {
        var monotonicMillis = 0L
        val sink = DiagnosticSink(bufferCapacity = 3, clock = { monotonicMillis })

        for (i in 1..5) {
            monotonicMillis = (100 * i).toLong()
            sink.emit(DiagnosticCode.RATE_LIMIT_HIT, Severity.WARN, "event $i")
        }

        val collected = sink.events.replayCache
        assertEquals(3, collected.size, "Buffer retains only bufferCapacity events")
        assertEquals("event 3", collected[0].payload["message"])
        assertEquals("event 4", collected[1].payload["message"])
        assertEquals("event 5", collected[2].payload["message"])
    }

    @Test
    fun overflowKeepsNewestEventsInBuffer() {
        var ms = 0L
        val sink = DiagnosticSink(bufferCapacity = 2, clock = { ms })

        ms = 1L; sink.emit(DiagnosticCode.ROUTE_CHANGED, Severity.INFO, "e1")
        ms = 2L; sink.emit(DiagnosticCode.ROUTE_CHANGED, Severity.INFO, "e2")
        ms = 3L; sink.emit(DiagnosticCode.RATE_LIMIT_HIT, Severity.WARN, "e3")
        ms = 4L; sink.emit(DiagnosticCode.RATE_LIMIT_HIT, Severity.WARN, "e4")
        ms = 5L; sink.emit(DiagnosticCode.RATE_LIMIT_HIT, Severity.WARN, "e5")

        val events = sink.events.replayCache
        assertEquals(2, events.size, "Buffer holds exactly 2")
        assertEquals("e4", events[0].payload["message"])
        assertEquals("e5", events[1].payload["message"])
    }

    // --- SharedFlow reactive API tests ---

    @Test
    fun eventsFlowReceivesEmittedEvents() = runTest {
        var ms = 0L
        val sink = DiagnosticSink(bufferCapacity = 16, clock = { ms })

        val received = mutableListOf<DiagnosticEvent>()
        val job = launch {
            sink.events.take(2).toList(received)
        }
        testScheduler.advanceUntilIdle()

        ms = 10L; sink.emit(DiagnosticCode.ROUTE_CHANGED, Severity.INFO, "a")
        ms = 20L; sink.emit(DiagnosticCode.PEER_PRESENCE_EVICTED, Severity.WARN, "b")
        testScheduler.advanceUntilIdle()

        job.join()

        assertEquals(2, received.size)
        assertEquals(DiagnosticCode.ROUTE_CHANGED, received[0].code)
        assertEquals("a", received[0].payload["message"])
        assertEquals(DiagnosticCode.PEER_PRESENCE_EVICTED, received[1].code)
        assertEquals("b", received[1].payload["message"])
    }

    @Test
    fun sharedFlowDropsOldestOnOverflow() {
        val sink = DiagnosticSink(bufferCapacity = 2, clock = { 0L })

        repeat(4) { i ->
            sink.emit(DiagnosticCode.RATE_LIMIT_HIT, Severity.WARN, "ev$i")
        }

        val replay = sink.events.replayCache
        assertEquals(2, replay.size)
        assertEquals("ev2", replay[0].payload["message"])
        assertEquals("ev3", replay[1].payload["message"])
    }

    @Test
    fun droppedCountIsAlwaysZeroWithSharedFlow() {
        val sink = DiagnosticSink(bufferCapacity = 2, clock = { 0L })

        repeat(10) {
            sink.emit(DiagnosticCode.RATE_LIMIT_HIT, Severity.WARN, "x")
        }

        val events = sink.events.replayCache
        assertTrue(events.all { it.droppedCount == 0 }, "All events should have droppedCount=0")
    }
}
