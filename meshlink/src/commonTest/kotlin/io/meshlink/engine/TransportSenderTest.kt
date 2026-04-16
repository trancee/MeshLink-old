package io.meshlink.engine

import io.meshlink.config.MeshLinkConfig
import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.transport.AdvertisementEvent
import io.meshlink.transport.BleTransport
import io.meshlink.transport.IncomingData
import io.meshlink.transport.L2capManager
import io.meshlink.transport.PeerLostEvent
import io.meshlink.util.RateLimitPolicy
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TransportSenderTest {

    private val peerA = ByteArray(12) { 0x0A }

    /** Fake BLE transport that captures sent frames. */
    private class FakeBleTransport : BleTransport {
        val sentFrames = mutableListOf<Pair<ByteArray, ByteArray>>()
        var shouldThrow = false

        override val localPeerId: ByteArray = ByteArray(12) { 0x01 }
        override var advertisementServiceData: ByteArray = ByteArray(0)
        override val advertisementEvents: Flow<AdvertisementEvent> = MutableSharedFlow()
        override val peerLostEvents: Flow<PeerLostEvent> = MutableSharedFlow()
        override val incomingData: Flow<IncomingData> = MutableSharedFlow()

        override suspend fun startAdvertisingAndScanning() {}
        override suspend fun stopAll() {}
        override suspend fun sendToPeer(peerId: ByteArray, data: ByteArray) {
            if (shouldThrow) throw RuntimeException("Transport error")
            sentFrames.add(peerId to data)
        }
    }

    private fun createSender(
        fakeBle: FakeBleTransport = FakeBleTransport(),
        config: MeshLinkConfig = MeshLinkConfig(requireEncryption = false, l2capEnabled = false),
    ): Pair<TransportSender, FakeBleTransport> {
        val sender = TransportSender(
            bleTransport = fakeBle,
            securityEngine = null,
            l2capManager = L2capManager(),
            rateLimitPolicy = RateLimitPolicy(config) { 0L },
            diagnosticSink = DiagnosticSink(),
            l2capEnabled = config.l2capEnabled,
        )
        return sender to fakeBle
    }

    @Test
    fun plainFrameIsSentViaBleTransport() = runTest {
        val (sender, fakeBle) = createSender()
        val frame = byteArrayOf(0x05, 0x01, 0x02) // arbitrary non-handshake frame

        sender.sendFrame(peerA, frame)

        assertEquals(1, fakeBle.sentFrames.size)
        assertTrue(fakeBle.sentFrames[0].second.contentEquals(frame))
    }

    @Test
    fun rateLimitedFrameIsDropped() = runTest {
        // Config with very low aggregate rate limit
        val config = MeshLinkConfig(
            requireEncryption = false,
            l2capEnabled = false,
            advanced = io.meshlink.config.MeshLinkInternalConfig(
                neighborAggregateLimitPerMin = 1,
            ),
        )
        val fakeBle = FakeBleTransport()
        val sender = TransportSender(
            bleTransport = fakeBle,
            securityEngine = null,
            l2capManager = L2capManager(),
            rateLimitPolicy = RateLimitPolicy(config) { 0L },
            diagnosticSink = DiagnosticSink(),
            l2capEnabled = false,
        )

        // First send should succeed
        sender.sendFrame(peerA, byteArrayOf(0x05))
        assertEquals(1, fakeBle.sentFrames.size)

        // Second send to same peer should be rate-limited
        sender.sendFrame(peerA, byteArrayOf(0x05))
        assertEquals(1, fakeBle.sentFrames.size, "Rate-limited frame should not be sent")
    }

    @Test
    fun transportErrorRecordsFailure() = runTest {
        val fakeBle = FakeBleTransport()
        fakeBle.shouldThrow = true
        val diagnosticSink = DiagnosticSink()
        val sender = TransportSender(
            bleTransport = fakeBle,
            securityEngine = null,
            l2capManager = L2capManager(),
            rateLimitPolicy = RateLimitPolicy(MeshLinkConfig(requireEncryption = false)) { 0L },
            diagnosticSink = diagnosticSink,
            l2capEnabled = false,
        )

        // Should not throw — error is caught and recorded
        sender.sendFrame(peerA, byteArrayOf(0x05))

        // Verify diagnostic was emitted
        val events = mutableListOf<io.meshlink.diagnostics.DiagnosticEvent>()
        @Suppress("DEPRECATION")
        diagnosticSink.drainTo(events)
        assertTrue(events.any { it.code == io.meshlink.diagnostics.DiagnosticCode.SEND_FAILED })
    }

    @Test
    fun connectionPriorityDelegatesToBleTransport() = runTest {
        val (sender, _) = createSender()
        // Should not throw
        sender.requestConnectionPriority(peerA, highPriority = true)
    }
}
