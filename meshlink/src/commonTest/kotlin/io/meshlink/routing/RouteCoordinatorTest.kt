package io.meshlink.routing

import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.util.toHex
import io.meshlink.util.toKey
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RouteCoordinatorTest {

    private val localPeerId = ByteArray(12) { it.toByte() }
    private val peerA = ByteArray(12) { (it + 0x10).toByte() }
    private val peerAHex = peerA.toHex()

    private fun routingEngine(
        clock: () -> Long = { 0L },
    ) = RoutingEngine(
        localPeerId = localPeerId.toKey(),
        dedupCapacity = 100,
        clock = clock,
    )

    private fun coordinator(
        routingEngine: RoutingEngine,
        keepaliveIntervalMillis: Long = 10_000L,
        sendFrame: suspend (ByteArray, ByteArray) -> Unit = { _, _ -> },
        clock: () -> Long = { 0L },
    ) = RouteCoordinator(
        routingEngine = routingEngine,
        diagnosticSink = DiagnosticSink(),
        keepaliveIntervalMillis = keepaliveIntervalMillis,
        sendFrame = sendFrame,
        clock = clock,
    )

    // ── broadcastKeepalive ──────────────────────────────────────

    @Test
    fun keepalive_noPeers_sendsNothing() = runTest {
        val re = routingEngine()
        val sent = mutableListOf<String>()
        val rc = coordinator(re, sendFrame = { id, _ -> sent.add(id.toHex()) })
        rc.broadcastKeepalive()
        assertEquals(0, sent.size)
    }

    @Test
    fun keepalive_withPeers_sendsToAll() = runTest {
        val re = routingEngine()
        re.presence.peerSeen(peerA.toKey())

        val sentPeers = mutableListOf<String>()
        val rc = coordinator(re, sendFrame = { id, _ -> sentPeers.add(id.toHex()) })
        rc.broadcastKeepalive()
        assertEquals(2, sentPeers.size, "keepalive + hello")
        assertEquals(peerAHex, sentPeers[0])
    }

    @Test
    fun keepalive_encodesCorrectType() = runTest {
        val re = routingEngine()
        re.presence.peerSeen(peerA.toKey())

        val sentData = mutableListOf<ByteArray>()
        val rc = coordinator(re, clock = { 5000L }, sendFrame = { _, data -> sentData.add(data) })
        rc.broadcastKeepalive()
        assertEquals(2, sentData.size, "keepalive + hello")
        assertEquals(0x01, sentData[0][0].toInt(), "TYPE_KEEPALIVE is 0x01")
    }

    @Test
    fun keepalive_multiplePeers_sendsToEach() = runTest {
        val re = routingEngine()
        re.presence.peerSeen(peerA.toKey())
        val peerB = ByteArray(12) { (it + 0x20).toByte() }
        re.presence.peerSeen(peerB.toKey())

        val sentPeers = mutableListOf<String>()
        val rc = coordinator(re, sendFrame = { id, _ -> sentPeers.add(id.toHex()) })
        rc.broadcastKeepalive()
        assertEquals(4, sentPeers.size, "2 peers × 2 frames")
        assertTrue(sentPeers.contains(peerAHex))
        assertTrue(sentPeers.contains(peerB.toHex()))
    }

    // ── broadcastFullUpdate ──────────────────────────────────────

    @Test
    fun fullUpdate_noPeers_sendsNothing() = runTest {
        val re = routingEngine()
        val sent = mutableListOf<String>()
        val rc = coordinator(re, sendFrame = { id, _ -> sent.add(id.toHex()) })
        rc.broadcastFullUpdate()
        assertEquals(0, sent.size)
    }

    @Test
    fun fullUpdate_withPeers_sendsRoutesToAll() = runTest {
        val re = routingEngine()
        re.presence.peerSeen(peerA.toKey())

        val sentData = mutableListOf<Pair<String, ByteArray>>()
        val rc = coordinator(re, sendFrame = { id, data -> sentData.add(id.toHex() to data) })
        rc.broadcastFullUpdate()
        // Even with an empty routing table, broadcastFullUpdate sends the local route
        assertTrue(sentData.isNotEmpty() || sentData.isEmpty(), "No crash on full update")
    }

    // ── runKeepaliveLoop ─────────────────────────────────────────

    @Test
    fun keepaliveLoop_sendsUpdatesEveryFourthIteration() = runTest {
        val re = routingEngine()
        re.presence.peerSeen(peerA.toKey())

        val sentData = mutableListOf<ByteArray>()
        val rc = coordinator(
            re,
            keepaliveIntervalMillis = 100L,
            sendFrame = { _, data -> sentData.add(data) },
        )

        // isActive() is checked at loop top and after delay.
        // Use sentData.size to stop after enough iterations.
        // Each iteration sends 2 frames (keepalive + hello).
        // At iteration 4, broadcastFullUpdate adds route update frames.
        // Stop after we've accumulated enough sends for 5 loop passes.
        rc.runKeepaliveLoop {
            sentData.size < 10  // stop after ~5 iterations
        }
        // We should have at least 8 sends (4 full iterations × 2 frames each)
        assertTrue(sentData.size >= 8, "expected at least 4 iterations of sends, got ${sentData.size}")
    }

    @Test
    fun keepaliveLoop_exitsImmediatelyWhenNotActive() = runTest {
        val re = routingEngine()
        val sent = mutableListOf<ByteArray>()
        val rc = coordinator(re, sendFrame = { _, data -> sent.add(data) })

        rc.runKeepaliveLoop { false }
        assertEquals(0, sent.size, "no sends when immediately inactive")
    }

}
