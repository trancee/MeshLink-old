package io.meshlink.crypto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SecurityEngineIdentityBundleTest {

    @Test
    fun handshakePayloadLegacySize() {
        val payload = HandshakePayload(
            protocolVersion = 0x0101u,
            capabilityFlags = HandshakePayload.CAP_L2CAP,
            l2capPsm = 128u,
        )
        val encoded = payload.encode()
        assertEquals(HandshakePayload.LEGACY_SIZE, encoded.size)
    }

    @Test
    fun handshakePayloadLegacyDecode() {
        val payload = HandshakePayload(
            protocolVersion = 0x0101u,
            capabilityFlags = HandshakePayload.CAP_L2CAP,
            l2capPsm = 128u,
        )
        val encoded = payload.encode()
        assertEquals(HandshakePayload.LEGACY_SIZE, encoded.size)
        val decoded = HandshakePayload.decode(encoded)
        assertEquals(payload.protocolVersion, decoded.protocolVersion)
        assertEquals(payload.capabilityFlags, decoded.capabilityFlags)
        assertEquals(payload.l2capPsm, decoded.l2capPsm)
        assertNull(decoded.ed25519PublicKey)
    }

    @Test
    fun handshakePayloadExtendedSize() {
        val ed25519Key = ByteArray(32) { (it + 10).toByte() }
        val payload = HandshakePayload(
            protocolVersion = 0x0102u,
            capabilityFlags = 0u,
            l2capPsm = 0u,
            ed25519PublicKey = ed25519Key,
        )
        val encoded = payload.encode()
        assertEquals(HandshakePayload.EXTENDED_SIZE, encoded.size)
    }

    @Test
    fun handshakePayloadExtendedRoundTrip() {
        val ed25519Key = ByteArray(32) { (it + 10).toByte() }
        val payload = HandshakePayload(
            protocolVersion = 0x0102u,
            capabilityFlags = 0u,
            l2capPsm = 0u,
            ed25519PublicKey = ed25519Key,
        )
        val encoded = payload.encode()
        assertEquals(HandshakePayload.EXTENDED_SIZE, encoded.size)
        val decoded = HandshakePayload.decode(encoded)
        assertEquals(payload.protocolVersion, decoded.protocolVersion)
        assertEquals(payload.capabilityFlags, decoded.capabilityFlags)
        assertEquals(payload.l2capPsm, decoded.l2capPsm)
        assertNotNull(decoded.ed25519PublicKey)
        assertTrue(ed25519Key.contentEquals(decoded.ed25519PublicKey!!))
    }

    @Test
    fun handshakePayloadExtendedWithCapabilities() {
        val ed25519Key = ByteArray(32) { (it + 20).toByte() }
        val payload = HandshakePayload(
            protocolVersion = 0x0103u,
            capabilityFlags = HandshakePayload.CAP_L2CAP,
            l2capPsm = 256u,
            ed25519PublicKey = ed25519Key,
        )
        val encoded = payload.encode()
        val decoded = HandshakePayload.decode(encoded)
        assertEquals(0x0103u, decoded.protocolVersion)
        assertEquals(HandshakePayload.CAP_L2CAP, decoded.capabilityFlags)
        assertEquals(256u, decoded.l2capPsm)
        assertTrue(ed25519Key.contentEquals(decoded.ed25519PublicKey!!))
    }

    @Test
    fun handshakePayloadBackwardCompatibility() {
        val ed25519Key = ByteArray(32) { (it + 10).toByte() }
        val extended = HandshakePayload(
            protocolVersion = 0x0103u,
            capabilityFlags = HandshakePayload.CAP_L2CAP,
            l2capPsm = 256u,
            ed25519PublicKey = ed25519Key,
        )
        val encoded = extended.encode()
        // Decode as legacy (first 5 bytes only)
        val legacyData = encoded.copyOfRange(0, HandshakePayload.LEGACY_SIZE)
        val legacyDecoded = HandshakePayload.decode(legacyData)
        assertEquals(0x0103u, legacyDecoded.protocolVersion)
        assertEquals(HandshakePayload.CAP_L2CAP, legacyDecoded.capabilityFlags)
        assertEquals(256u, legacyDecoded.l2capPsm)
        assertNull(legacyDecoded.ed25519PublicKey)
    }

    @Test
    fun handshakePayloadExtendedDecodesLegacy() {
        val legacy = HandshakePayload(
            protocolVersion = 0x0104u,
            capabilityFlags = 0u,
            l2capPsm = 512u,
        )
        val encoded = legacy.encode()
        assertEquals(HandshakePayload.LEGACY_SIZE, encoded.size)
        // Extended decoder should still work
        val decoded = HandshakePayload.decode(encoded)
        assertEquals(legacy.protocolVersion, decoded.protocolVersion)
        assertEquals(legacy.capabilityFlags, decoded.capabilityFlags)
        assertEquals(legacy.l2capPsm, decoded.l2capPsm)
        assertNull(decoded.ed25519PublicKey)
    }

    @Test
    fun handshakePayloadEqualityWithKey() {
        val key = ByteArray(32) { it.toByte() }
        val payload1 = HandshakePayload(
            protocolVersion = 0x0101u,
            capabilityFlags = 0u,
            l2capPsm = 0u,
            ed25519PublicKey = key,
        )
        val payload2 = HandshakePayload(
            protocolVersion = 0x0101u,
            capabilityFlags = 0u,
            l2capPsm = 0u,
            ed25519PublicKey = key.copyOf(),
        )
        assertEquals(payload1, payload2)
    }

    @Test
    fun handshakePayloadEqualityWithoutKey() {
        val payload1 = HandshakePayload(
            protocolVersion = 0x0101u,
            capabilityFlags = HandshakePayload.CAP_L2CAP,
            l2capPsm = 128u,
        )
        val payload2 = HandshakePayload(
            protocolVersion = 0x0101u,
            capabilityFlags = HandshakePayload.CAP_L2CAP,
            l2capPsm = 128u,
        )
        assertEquals(payload1, payload2)
    }

    @Test
    fun handshakePayloadInequalityWithDifferentKeys() {
        val key1 = ByteArray(32) { it.toByte() }
        val key2 = ByteArray(32) { (it + 1).toByte() }
        val payload1 = HandshakePayload(
            protocolVersion = 0x0101u,
            capabilityFlags = 0u,
            l2capPsm = 0u,
            ed25519PublicKey = key1,
        )
        val payload2 = HandshakePayload(
            protocolVersion = 0x0101u,
            capabilityFlags = 0u,
            l2capPsm = 0u,
            ed25519PublicKey = key2,
        )
        assertTrue(payload1 != payload2)
    }

    @Test
    fun handshakePayloadHashCodeConsistency() {
        val key = ByteArray(32) { it.toByte() }
        val payload1 = HandshakePayload(
            protocolVersion = 0x0101u,
            capabilityFlags = 0u,
            l2capPsm = 0u,
            ed25519PublicKey = key,
        )
        val payload2 = HandshakePayload(
            protocolVersion = 0x0101u,
            capabilityFlags = 0u,
            l2capPsm = 0u,
            ed25519PublicKey = key.copyOf(),
        )
        assertEquals(payload1.hashCode(), payload2.hashCode())
    }

    @Test
    fun handshakePayloadEncodeWithExtendedKeyPreservesBytes() {
        val ed25519Key = ByteArray(32) { (it * 7 % 256).toByte() }
        val payload = HandshakePayload(
            protocolVersion = 0x0102u,
            capabilityFlags = HandshakePayload.CAP_L2CAP,
            l2capPsm = 100u,
            ed25519PublicKey = ed25519Key,
        )
        val encoded = payload.encode()
        // Verify the key is in the right place
        val extractedKey = encoded.copyOfRange(5, 37)
        assertTrue(ed25519Key.contentEquals(extractedKey))
    }

    @Test
    fun peerIdentityBundleEquality() {
        val key1 = ByteArray(32) { it.toByte() }
        val key2 = ByteArray(32) { (it + 1).toByte() }
        val bundle1 = PeerIdentityBundle(key1, key2)
        val bundle2 = PeerIdentityBundle(key1.copyOf(), key2.copyOf())
        assertEquals(bundle1, bundle2)
    }

    @Test
    fun peerIdentityBundleWithNullEd25519() {
        val key = ByteArray(32) { it.toByte() }
        val bundle = PeerIdentityBundle(key, null)
        assertNull(bundle.ed25519Key)
        assertTrue(!bundle.hasBroadcastKeyTrust)
    }

    @Test
    fun peerIdentityBundleWithEd25519HasTrust() {
        val x = ByteArray(32) { it.toByte() }
        val ed = ByteArray(32) { (it + 50).toByte() }
        val bundle = PeerIdentityBundle(x, ed)
        assertNotNull(bundle.ed25519Key)
        assertTrue(bundle.hasBroadcastKeyTrust)
    }
}
