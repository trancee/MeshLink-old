package io.meshlink.engine

import io.meshlink.crypto.CryptoProvider
import io.meshlink.crypto.PureKotlinCryptoProvider
import io.meshlink.crypto.SecurityEngine
import io.meshlink.crypto.TrustMode
import io.meshlink.peer.PeerQueryService
import io.meshlink.routing.RoutingEngine
import io.meshlink.util.toKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IdentityManagerTest {

    private val crypto: CryptoProvider = PureKotlinCryptoProvider()
    private val localPeerId = ByteArray(12) { 0xAA.toByte() }
    private val remotePeerId = ByteArray(12) { 0xBB.toByte() }

    private fun createManager(
        cryptoProvider: CryptoProvider? = crypto,
    ): IdentityManager {
        val se = cryptoProvider?.let {
            SecurityEngine(crypto = it, localPeerId = localPeerId)
        }
        val routingEngine = RoutingEngine(localPeerId = localPeerId.toKey())
        val peerQueryService = PeerQueryService(
            routingEngine = routingEngine,
            securityEngine = se,
        )
        return IdentityManager(
            securityEngine = se,
            crypto = cryptoProvider,
            trustMode = TrustMode.SOFT_REPIN,
            secureStorage = null,
            peerPublicKey = { peerQueryService.peerPublicKey(it) },
        )
    }

    @Test
    fun fingerprintIsSymmetric() {
        val managerA = createManager()
        val managerB = createManager()

        // Register each other's keys
        val seA = SecurityEngine(crypto = crypto, localPeerId = localPeerId)
        val seB = SecurityEngine(crypto = crypto, localPeerId = remotePeerId)

        // Build an IdentityManager where both peers know each other
        val routingA = RoutingEngine(localPeerId = localPeerId.toKey())
        val pqsA = PeerQueryService(routingEngine = routingA, securityEngine = seA)
        seA.registerPeerKey(remotePeerId.toKey(), seB.localPublicKey)

        val routingB = RoutingEngine(localPeerId = remotePeerId.toKey())
        val pqsB = PeerQueryService(routingEngine = routingB, securityEngine = seB)
        seB.registerPeerKey(localPeerId.toKey(), seA.localPublicKey)

        val imA = IdentityManager(
            securityEngine = seA,
            crypto = crypto,
            trustMode = TrustMode.SOFT_REPIN,
            secureStorage = null,
            peerPublicKey = { pqsA.peerPublicKey(it) },
        )
        val imB = IdentityManager(
            securityEngine = seB,
            crypto = crypto,
            trustMode = TrustMode.SOFT_REPIN,
            secureStorage = null,
            peerPublicKey = { pqsB.peerPublicKey(it) },
        )

        val fpA = imA.peerFingerprint(remotePeerId.toKey().toString())
        val fpB = imB.peerFingerprint(localPeerId.toKey().toString())

        assertNotNull(fpA)
        assertNotNull(fpB)
        assertEquals(fpA, fpB, "Fingerprint must be symmetric")
        assertEquals(12, fpA.length, "Fingerprint must be 12 digits")
    }

    @Test
    fun fingerprintReturnsNullWithoutCrypto() {
        val im = IdentityManager(
            securityEngine = null,
            crypto = null,
            trustMode = TrustMode.SOFT_REPIN,
            secureStorage = null,
            peerPublicKey = { null },
        )
        assertNull(im.peerFingerprint("deadbeef"))
    }

    @Test
    fun repinFailsForUnknownPeer() {
        val im = createManager()
        val result = im.repinKey("aabbccddeeff00112233")
        assertTrue(result.isFailure)
    }

    @Test
    fun repinFailsWithoutCrypto() {
        val im = IdentityManager(
            securityEngine = null,
            crypto = null,
            trustMode = TrustMode.SOFT_REPIN,
            secureStorage = null,
            peerPublicKey = { null },
        )
        val result = im.repinKey("some_peer")
        assertTrue(result.isFailure)
    }

    @Test
    fun rotateIdentityFailsWithoutCrypto() {
        val im = IdentityManager(
            securityEngine = null,
            crypto = null,
            trustMode = TrustMode.SOFT_REPIN,
            secureStorage = null,
            peerPublicKey = { null },
        )
        val result = im.rotateIdentity { 0L }
        assertTrue(result.isFailure)
    }

    @Test
    fun rotateIdentityReturnsAnnouncementBytes() {
        val im = createManager()
        val result = im.rotateIdentity { 12345L }
        assertTrue(result.isSuccess)
        val announcement = result.getOrThrow()
        // Rotation announcement starts with TYPE_ROTATION (0x02)
        assertEquals(0x02, announcement[0].toInt())
    }

    @Test
    fun verifyTrustReturnsFirstSeenForNewPeer() {
        val im = createManager()
        val fakeKey = ByteArray(32) { it.toByte() }
        val result = im.verifyTrust("aabbccddeeff00112233", fakeKey)
        assertIs<io.meshlink.crypto.VerifyResult.FirstSeen>(result)
    }

    @Test
    fun verifyTrustReturnsTrustedAfterRepinOnKnownPeer() {
        // Set up two SecurityEngines so the peer key is registered
        val seA = SecurityEngine(crypto = crypto, localPeerId = localPeerId)
        val seB = SecurityEngine(crypto = crypto, localPeerId = remotePeerId)
        seA.registerPeerKey(remotePeerId.toKey(), seB.localPublicKey)

        val routingA = RoutingEngine(localPeerId = localPeerId.toKey())
        val pqsA = PeerQueryService(routingEngine = routingA, securityEngine = seA)
        val im = IdentityManager(
            securityEngine = seA,
            crypto = crypto,
            trustMode = io.meshlink.crypto.TrustMode.SOFT_REPIN,
            secureStorage = null,
            peerPublicKey = { pqsA.peerPublicKey(it) },
        )

        val peerIdHex = remotePeerId.toKey().toString()

        // Before repin: verify returns FirstSeen (TOFU)
        val beforeRepin = im.verifyTrust(peerIdHex, seB.localPublicKey)
        assertIs<io.meshlink.crypto.VerifyResult.FirstSeen>(beforeRepin)

        // Repin the key
        val repinResult = im.repinKey(peerIdHex)
        assertTrue(repinResult.isSuccess)

        // After repin: verify returns Trusted
        val afterRepin = im.verifyTrust(peerIdHex, seB.localPublicKey)
        assertIs<io.meshlink.crypto.VerifyResult.Trusted>(afterRepin)
    }

    @Test
    fun verifyTrustReturnsFirstSeenWithNullTrustStore() {
        val im = IdentityManager(
            securityEngine = null,
            crypto = null,
            trustMode = io.meshlink.crypto.TrustMode.SOFT_REPIN,
            secureStorage = null,
            peerPublicKey = { null },
        )
        val result = im.verifyTrust("deadbeef", ByteArray(32))
        assertIs<io.meshlink.crypto.VerifyResult.FirstSeen>(result)
    }
}
