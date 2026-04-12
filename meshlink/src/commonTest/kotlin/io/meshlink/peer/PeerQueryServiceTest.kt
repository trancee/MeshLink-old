package io.meshlink.peer

import io.meshlink.crypto.CryptoProvider
import io.meshlink.crypto.SecurityEngine
import io.meshlink.routing.PresenceState
import io.meshlink.routing.RoutingEngine
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.toHex
import io.meshlink.util.toKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Boundary tests for [PeerQueryService]. Verifies peer detail
 * queries return correct data assembled from routing and crypto
 * subsystems.
 */
class PeerQueryServiceTest {

    private val localPeerId = ByteArray(12) { 0xAA.toByte() }

    private fun peerHex(fill: Byte): String =
        ByteArray(12) { fill }.toHex()

    private fun setup(withCrypto: Boolean = true): Triple<PeerQueryService, RoutingEngine, SecurityEngine?> {
        val routingEngine = RoutingEngine(localPeerId = localPeerId.toKey())
        val crypto = if (withCrypto) CryptoProvider() else null
        val securityEngine = crypto?.let { SecurityEngine(it) }
        val service = PeerQueryService(routingEngine, securityEngine)
        return Triple(service, routingEngine, securityEngine)
    }

    @Test
    fun unknownPeerReturnsNull() {
        val (service) = setup()
        assertNull(service.peerDetail(peerHex(0xBB.toByte())))
    }

    @Test
    fun knownPeerReturnsPeerDetail() {
        val (service, routing) = setup()
        val peerKey = ByteArray(12) { 0xBB.toByte() }.toKey()
        routing.presence.peerSeen(peerKey)

        val detail = service.peerDetail(peerHex(0xBB.toByte()))
        assertNotNull(detail)
        assertEquals(PresenceState.CONNECTED, detail.presenceState)
        assertTrue(detail.isDirectNeighbor)
    }

    @Test
    fun peerDetailIncludesRouteInfoWhenRouteExists() {
        val (service, routing) = setup()
        val neighbor = ByteArray(12) { 0xBB.toByte() }.toKey()
        val destination = ByteArray(12) { 0xCC.toByte() }.toKey()
        routing.presence.peerSeen(neighbor)
        routing.presence.peerSeen(destination)
        routing.addRoute(destination, neighbor, 3.5, 1u)

        val detail = service.peerDetail(peerHex(0xCC.toByte()))
        assertNotNull(detail)
        assertNotNull(detail.routeNextHop)
        assertEquals(3.5, detail.routeCost)
        assertEquals(1u, detail.routeSequenceNumber)
    }

    @Test
    fun peerPublicKeyReturnsNullWithoutCrypto() {
        val (service) = setup(withCrypto = false)
        assertNull(service.peerPublicKey(peerHex(0xBB.toByte())))
    }

    @Test
    fun allPeerDetailsReturnsAllKnownPeers() {
        val (service, routing) = setup()
        routing.presence.peerSeen(ByteArray(12) { 0xBB.toByte() }.toKey())
        routing.presence.peerSeen(ByteArray(12) { 0xCC.toByte() }.toKey())

        val details = service.allPeerDetails()
        assertEquals(2, details.size)
    }

    @Test
    fun peerWithFailuresReportsFailureRate() {
        val (service, routing) = setup()
        val peer = ByteArray(12) { 0xBB.toByte() }.toKey()
        routing.presence.peerSeen(peer)
        routing.recordNextHopFailure(peer)
        routing.recordNextHopSuccess(peer)

        val detail = service.peerDetail(peerHex(0xBB.toByte()))
        assertNotNull(detail)
        assertEquals(1, detail.nextHopFailureCount)
        assertTrue(detail.nextHopFailureRate > 0.0)
    }
}
