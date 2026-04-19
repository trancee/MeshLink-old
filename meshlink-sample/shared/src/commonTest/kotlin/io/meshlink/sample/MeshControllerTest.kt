package io.meshlink.sample

import io.meshlink.config.MeshLinkConfig
import io.meshlink.crypto.CryptoProvider
import io.meshlink.diagnostics.DiagnosticCode
import io.meshlink.diagnostics.DiagnosticEvent
import io.meshlink.diagnostics.Severity
import io.meshlink.transport.AdvertisementEvent
import io.meshlink.transport.BleTransport
import io.meshlink.transport.IncomingData
import io.meshlink.transport.PeerLostEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** No-op BLE transport for controller tests. */
private open class StubTransport : BleTransport {
    override val localPeerId: ByteArray = ByteArray(12) { it.toByte() }
    override var advertisementServiceData: ByteArray = ByteArray(0)
    override suspend fun startAdvertisingAndScanning() {}
    override suspend fun stopAll() {}
    override val advertisementEvents: Flow<AdvertisementEvent> = emptyFlow()
    override val peerLostEvents: Flow<PeerLostEvent> = emptyFlow()
    override suspend fun sendToPeer(peerId: ByteArray, data: ByteArray) {}
    override val incomingData: Flow<IncomingData> = emptyFlow()
}

private fun testController(
    clock: () -> Long = { 0L },
    transportFactory: () -> BleTransport = { StubTransport() }
): MeshController {
    val config = MeshLinkConfig.smallPayloadLowLatency { diagnosticsEnabled = true }
    val controller = MeshController(
        transportFactory = transportFactory,
        initialConfig = config,
        crypto = CryptoProvider(),
        clock = clock
    )
    controller.updateBluetoothState(true)
    return controller
}

/** Attach scope, start mesh, run block, then stop — ensures clean coroutine teardown. */
private suspend fun TestScope.withStarted(
    ctrl: MeshController,
    block: suspend () -> Unit
) {
    ctrl.attachScope(this)
    ctrl.execute(MeshCommand.Start)
    try {
        block()
    } finally {
        if (ctrl.state.value.isRunning) ctrl.execute(MeshCommand.Stop)
    }
}

private fun testDiagnosticEvent(
    code: DiagnosticCode = DiagnosticCode.MALFORMED_DATA,
    severity: Severity = Severity.WARN,
    monotonicMillis: Long = 1L,
    wallClockMillis: Long = monotonicMillis,
    droppedCount: Int = 0,
    payload: Map<String, Any> = emptyMap(),
): DiagnosticEvent = DiagnosticEvent(
    code = code,
    severity = severity,
    monotonicMillis = monotonicMillis,
    wallClockMillis = wallClockMillis,
    droppedCount = droppedCount,
    payload = payload,
)

@OptIn(ExperimentalCoroutinesApi::class)
class MeshControllerTest {

    // ── Initial state ────────────────────────────────────────────

    @Test
    fun initialStateIsNotRunning() {
        val ctrl = testController()
        assertFalse(ctrl.state.value.isRunning)
        assertFalse(ctrl.state.value.isPaused)
    }

    @Test
    fun initialConfigSnapshotPopulated() {
        val ctrl = testController()
        val cfg = ctrl.state.value.configSummary
        assertTrue(cfg.maxMessageSize > 0)
        assertTrue(cfg.mtu > 0)
        assertTrue(cfg.diagnosticsEnabled)
    }

    // ── Start / stop ─────────────────────────────────────────────

    @Test
    fun startWithoutScopeReturnsError() {
        val ctrl = testController()
        val result = ctrl.execute(MeshCommand.Start)
        assertIs<CommandResult.Error>(result)
        assertTrue(result.message.contains("scope"))
    }

    @Test
    fun startWithoutBluetoothReturnsError() = runTest {
        val config = MeshLinkConfig.smallPayloadLowLatency { diagnosticsEnabled = true }
        val ctrl = MeshController(
            transportFactory = { StubTransport() },
            initialConfig = config,
            crypto = CryptoProvider()
        )
        ctrl.attachScope(this)
        val result = ctrl.execute(MeshCommand.Start)
        assertIs<CommandResult.Error>(result)
        assertTrue(result.message.contains("Bluetooth"))
    }

    @Test
    fun startAndStopLifecycle() = runTest {
        val ctrl = testController()
        withStarted(ctrl) {
            assertTrue(ctrl.state.value.isRunning)
            assertTrue(ctrl.state.value.localPeerIdHex.isNotEmpty())
        }
        assertFalse(ctrl.state.value.isRunning)
    }

    @Test
    fun doubleStartReturnsError() = runTest {
        val ctrl = testController()
        withStarted(ctrl) {
            val result = ctrl.execute(MeshCommand.Start)
            assertIs<CommandResult.Error>(result)
            assertTrue(result.message.contains("already running"))
        }
    }

    @Test
    fun stopWhenNotRunningReturnsError() {
        val ctrl = testController()
        val result = ctrl.execute(MeshCommand.Stop)
        assertIs<CommandResult.Error>(result)
    }

    // ── Pause / resume ───────────────────────────────────────────

    @Test
    fun pauseAndResume() = runTest {
        val ctrl = testController()
        withStarted(ctrl) {
            val pauseResult = ctrl.execute(MeshCommand.Pause)
            assertIs<CommandResult.Success>(pauseResult)
            assertTrue(ctrl.state.value.isPaused)

            val resumeResult = ctrl.execute(MeshCommand.Resume)
            assertIs<CommandResult.Success>(resumeResult)
            assertFalse(ctrl.state.value.isPaused)
        }
    }

    @Test
    fun doublePauseReturnsError() = runTest {
        val ctrl = testController()
        withStarted(ctrl) {
            ctrl.execute(MeshCommand.Pause)
            val result = ctrl.execute(MeshCommand.Pause)
            assertIs<CommandResult.Error>(result)
        }
    }

    @Test
    fun resumeWhenNotPausedReturnsError() = runTest {
        val ctrl = testController()
        withStarted(ctrl) {
            val result = ctrl.execute(MeshCommand.Resume)
            assertIs<CommandResult.Error>(result)
        }
    }

    // ── Guard rails ──────────────────────────────────────────────

    @Test
    fun sendBeforeStartReturnsError() {
        val ctrl = testController()
        val result = ctrl.execute(MeshCommand.Send("000000000000000000000000", "hello"))
        assertIs<CommandResult.Error>(result)
    }

    @Test
    fun broadcastBeforeStartReturnsError() {
        val ctrl = testController()
        val result = ctrl.execute(MeshCommand.Broadcast("hello"))
        assertIs<CommandResult.Error>(result)
    }

    @Test
    fun healthBeforeStartReturnsError() {
        val ctrl = testController()
        val result = ctrl.execute(MeshCommand.Health)
        assertIs<CommandResult.Error>(result)
    }

    @Test
    fun peersBeforeStartReturnsError() {
        val ctrl = testController()
        val result = ctrl.execute(MeshCommand.ListPeers)
        assertIs<CommandResult.Error>(result)
    }

    @Test
    fun sweepBeforeStartReturnsError() {
        val ctrl = testController()
        val result = ctrl.execute(MeshCommand.Sweep)
        assertIs<CommandResult.Error>(result)
    }

    // ── Send with invalid peer ID ────────────────────────────────

    @Test
    fun sendWithInvalidHexReturnsError() = runTest {
        val ctrl = testController()
        withStarted(ctrl) {
            val result = ctrl.execute(MeshCommand.Send("zzzz", "hello"))
            assertIs<CommandResult.Error>(result)
            assertTrue(result.message.contains("Invalid hex"))
        }
    }

    // ── Query commands while running ─────────────────────────────

    @Test
    fun healthReturnsData() = runTest {
        val ctrl = testController()
        withStarted(ctrl) {
            val result = ctrl.execute(MeshCommand.Health)
            assertIs<CommandResult.Data>(result)
            assertTrue(result.lines.any { it.contains("Connected Peers") })
        }
    }

    @Test
    fun configReturnsData() {
        val ctrl = testController()
        val result = ctrl.execute(MeshCommand.Config)
        assertIs<CommandResult.Data>(result)
        assertTrue(result.lines.any { it.contains("MTU") })
    }

    @Test
    fun emptyLogReturnsData() {
        val config = MeshLinkConfig.smallPayloadLowLatency { diagnosticsEnabled = true }
        val ctrl = MeshController(
            transportFactory = { StubTransport() },
            initialConfig = config,
            crypto = CryptoProvider()
        )
        val result = ctrl.execute(MeshCommand.ShowLog())
        assertIs<CommandResult.Data>(result)
        assertTrue(result.lines.any { it.contains("empty") })
    }

    @Test
    fun diagnosticsBeforeStartReturnsError() {
        val ctrl = testController()
        val result = ctrl.execute(MeshCommand.Diagnostics)
        assertIs<CommandResult.Error>(result)
    }

    @Test
    fun diagnosticsReturnsBufferedEventsAndDrainsBuffer() = runTest {
        val ctrl = testController()
        withStarted(ctrl) {
            advanceUntilIdle()
            ctrl.bufferDiagnosticEvent(
                testDiagnosticEvent(
                    payload = mapOf("message" to "pre-handshake message rejected")
                )
            )

            val first = ctrl.execute(MeshCommand.Diagnostics)
            assertIs<CommandResult.Data>(first)
            assertEquals("Diagnostics (1 events)", first.label)
            assertEquals(1, first.lines.size)
            assertTrue(first.lines.single().contains("malformed data"))
            assertTrue(first.lines.single().contains("message=pre-handshake message rejected"))

            val second = ctrl.execute(MeshCommand.Diagnostics)
            assertIs<CommandResult.Data>(second)
            assertEquals(listOf("No buffered diagnostic events."), second.lines)
        }
    }

    @Test
    fun diagnosticsRetainsMostRecentBufferedEventsOnly() = runTest {
        val ctrl = testController()
        withStarted(ctrl) {
            advanceUntilIdle()
            repeat(260) { index ->
                ctrl.bufferDiagnosticEvent(
                    testDiagnosticEvent(
                        monotonicMillis = index.toLong(),
                        payload = mapOf("peer" to index.toString().padStart(3, '0'))
                    )
                )
            }

            val result = ctrl.execute(MeshCommand.Diagnostics)
            assertIs<CommandResult.Data>(result)
            assertEquals("Diagnostics (256 events)", result.label)
            assertEquals(256, result.lines.size)
            assertFalse(result.lines.any { it.contains("peer=000") })
            assertFalse(result.lines.any { it.contains("peer=001") })
            assertFalse(result.lines.any { it.contains("peer=002") })
            assertFalse(result.lines.any { it.contains("peer=003") })
            assertTrue(result.lines.first().contains("peer=004"))
            assertTrue(result.lines.last().contains("peer=259"))
        }
    }

    @Test
    fun listPeersWhenNoneReturnsEmptyData() = runTest {
        val ctrl = testController()
        withStarted(ctrl) {
            val result = ctrl.execute(MeshCommand.ListPeers)
            assertIs<CommandResult.Data>(result)
            assertTrue(result.lines.any { it.contains("No peers") })
        }
    }

    @Test
    fun peerDetailWithNoMatchReturnsError() = runTest {
        val ctrl = testController()
        withStarted(ctrl) {
            val result = ctrl.execute(MeshCommand.PeerDetail("abcdef"))
            assertIs<CommandResult.Error>(result)
            assertTrue(result.message.contains("No peer"))
        }
    }

    // ── Bluetooth state ──────────────────────────────────────────

    @Test
    fun bluetoothLossStopsMesh() = runTest {
        val ctrl = testController()
        ctrl.attachScope(this)
        ctrl.execute(MeshCommand.Start)
        assertTrue(ctrl.state.value.isRunning)

        ctrl.updateBluetoothState(false)
        assertFalse(ctrl.state.value.isRunning)
        assertFalse(ctrl.state.value.bluetoothAvailable)
        // Mesh already stopped by bluetooth loss — no cleanup needed
    }

    // ── Event log ────────────────────────────────────────────────

    @Test
    fun logEntriesAccumulate() = runTest {
        val ctrl = testController()
        withStarted(ctrl) {}
        val log = ctrl.state.value.eventLog
        assertTrue(log.size >= 2)
        assertTrue(log.any { it.tag == "STARTED" })
        assertTrue(log.any { it.tag == "STOPPED" })
    }

    @Test
    fun showLogReturnsFormattedEntries() = runTest {
        val ctrl = testController()
        withStarted(ctrl) {
            val result = ctrl.execute(MeshCommand.ShowLog(5))
            assertIs<CommandResult.Data>(result)
            assertTrue(result.lines.isNotEmpty())
        }
    }

    // ── Apply preset ─────────────────────────────────────────────

    @Test
    fun applyPresetUpdatesConfig() {
        val ctrl = testController()
        ctrl.execute(MeshCommand.ApplyPreset("largePayloadHighThroughput"))
        assertTrue(ctrl.state.value.configSummary.maxMessageSize > 10_000)
    }

    // ── Identity ─────────────────────────────────────────────────

    @Test
    fun rotateIdentityBeforeStartReturnsError() {
        val ctrl = testController()
        val result = ctrl.execute(MeshCommand.RotateIdentity)
        assertIs<CommandResult.Error>(result)
    }

    @Test
    fun rotateIdentityWhenRunning() = runTest {
        val ctrl = testController()
        withStarted(ctrl) {
            val result = ctrl.execute(MeshCommand.RotateIdentity)
            assertIs<CommandResult.Success>(result)
        }
    }

    // ── Sweep and shed ───────────────────────────────────────────

    @Test
    fun sweepWhenRunning() = runTest {
        val ctrl = testController()
        withStarted(ctrl) {
            val result = ctrl.execute(MeshCommand.Sweep)
            assertIs<CommandResult.Success>(result)
            assertTrue(result.message.contains("transfers="))
        }
    }

    @Test
    fun shedMemoryWhenRunning() = runTest {
        val ctrl = testController()
        withStarted(ctrl) {
            val result = ctrl.execute(MeshCommand.ShedMemory)
            assertIs<CommandResult.Success>(result)
        }
    }

    // ── Power mode ───────────────────────────────────────────────

    @Test
    fun setInvalidPowerModeReturnsError() = runTest {
        val ctrl = testController()
        withStarted(ctrl) {
            val result = ctrl.execute(MeshCommand.SetPowerMode("INVALID"))
            assertIs<CommandResult.Error>(result)
        }
    }

    @Test
    fun setValidPowerMode() = runTest {
        val ctrl = testController()
        withStarted(ctrl) {
            val result = ctrl.execute(MeshCommand.SetPowerMode("PERFORMANCE"))
            assertIs<CommandResult.Success>(result)
        }
    }

    @Test
    fun setAutoPowerMode() = runTest {
        val ctrl = testController()
        withStarted(ctrl) {
            val result = ctrl.execute(MeshCommand.SetPowerMode(null))
            assertIs<CommandResult.Success>(result)
            assertTrue(result.message.contains("Auto"))
        }
    }

    // ── Battery ──────────────────────────────────────────────────

    @Test
    fun updateBatteryWhenRunning() = runTest {
        val ctrl = testController()
        withStarted(ctrl) {
            val result = ctrl.execute(MeshCommand.UpdateBattery(50, true))
            assertIs<CommandResult.Success>(result)
            assertTrue(result.message.contains("50%"))
            assertTrue(result.message.contains("⚡"))
        }
    }

    // ── File size guard ──────────────────────────────────────────

    @Test
    fun sendFileTooLargeReturnsError() = runTest {
        val ctrl = testController()
        withStarted(ctrl) {
            val hugeData = ByteArray(10_000_000)
            val result = ctrl.execute(MeshCommand.SendFile("000000000000000000000000", "huge.bin", hugeData))
            assertIs<CommandResult.Error>(result)
            assertTrue(result.message.contains("too large"))
        }
    }

    @Test
    fun broadcastFileTooLargeReturnsError() = runTest {
        val ctrl = testController()
        withStarted(ctrl) {
            val hugeData = ByteArray(10_000_000)
            val result = ctrl.execute(MeshCommand.BroadcastFile("huge.bin", hugeData))
            assertIs<CommandResult.Error>(result)
            assertTrue(result.message.contains("too large"))
        }
    }
}
