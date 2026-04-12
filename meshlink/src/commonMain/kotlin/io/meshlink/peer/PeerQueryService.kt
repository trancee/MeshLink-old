package io.meshlink.peer

import io.meshlink.crypto.SecurityEngine
import io.meshlink.model.PeerDetail
import io.meshlink.routing.RoutingEngine
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.toBytes
import io.meshlink.util.toHex

/**
 * Provides peer detail queries, extracted from MeshLink for clarity.
 */
internal class PeerQueryService(
    private val routingEngine: RoutingEngine,
    private val securityEngine: SecurityEngine?,
) {

    fun peerPublicKey(peerIdHex: String): ByteArray? =
        securityEngine?.peerPublicKey(ByteArrayKey(peerIdHex.toBytes()))

    fun peerDetail(peerIdHex: String): PeerDetail? {
        val peerId = ByteArrayKey(peerIdHex.toBytes())
        val state = routingEngine.presence.state(peerId) ?: return null
        val route = routingEngine.bestRoute(peerId)
        val connectedIds = routingEngine.presence.connectedPeerIds()
        val pubKey = securityEngine?.peerPublicKey(peerId)
        return PeerDetail(
            peerIdHex = peerIdHex,
            presenceState = state,
            isDirectNeighbor = peerId in connectedIds,
            routeNextHop = route?.nextHop?.toString(),
            routeCost = route?.cost,
            routeSequenceNumber = route?.sequenceNumber,
            publicKeyHex = pubKey?.toHex(),
            nextHopFailureRate = routingEngine.nextHopFailureRate(peerId),
            nextHopFailureCount = routingEngine.nextHopFailureCount(peerId),
        )
    }

    fun allPeerDetails(): List<PeerDetail> {
        val allIds = routingEngine.presence.allPeerIds()
        val connectedIds = routingEngine.presence.connectedPeerIds()
        val allRoutes = routingEngine.allBestRoutes().associateBy { it.destination }
        return allIds.mapNotNull { peerId ->
            val state = routingEngine.presence.state(peerId) ?: return@mapNotNull null
            val route = allRoutes[peerId]
            val pubKey = securityEngine?.peerPublicKey(peerId)
            PeerDetail(
                peerIdHex = peerId.toString(),
                presenceState = state,
                isDirectNeighbor = peerId in connectedIds,
                routeNextHop = route?.nextHop?.toString(),
                routeCost = route?.cost,
                routeSequenceNumber = route?.sequenceNumber,
                publicKeyHex = pubKey?.toHex(),
                nextHopFailureRate = routingEngine.nextHopFailureRate(peerId),
                nextHopFailureCount = routingEngine.nextHopFailureCount(peerId),
            )
        }
    }
}
