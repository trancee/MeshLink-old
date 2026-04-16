package io.meshlink.transport

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tests for [GattPeerIdFraming] — the 12-byte sender peer ID prefix
 * applied to every GATT characteristic write for BLE address rotation
 * resilience (Android RPA, iOS central/peripheral identifier mismatch).
 */
class GattPeerIdFramingTest {

    private val peerId = ByteArray(12) { (it + 0xA0).toByte() }

    // ── frame() ──────────────────────────────────────────────────

    @Test
    fun framePrependsExactly12BytePeerId() {
        val payload = byteArrayOf(0x00, 0x01, 0x02)
        val framed = GattPeerIdFraming.frame(peerId, payload)
        assertEquals(12 + 3, framed.size)
        assertContentEquals(peerId, framed.copyOfRange(0, 12))
        assertContentEquals(payload, framed.copyOfRange(12, 15))
    }

    @Test
    fun frameWithEmptyPayload() {
        val framed = GattPeerIdFraming.frame(peerId, ByteArray(0))
        assertEquals(12, framed.size)
        assertContentEquals(peerId, framed)
    }

    @Test
    fun frameWithLargePayload() {
        val payload = Random(42).nextBytes(512)
        val framed = GattPeerIdFraming.frame(peerId, payload)
        assertEquals(12 + 512, framed.size)
        assertContentEquals(peerId, framed.copyOfRange(0, 12))
        assertContentEquals(payload, framed.copyOfRange(12, 524))
    }

    @Test
    fun frameRejectsTooShortPeerId() {
        assertFailsWith<IllegalArgumentException> {
            GattPeerIdFraming.frame(ByteArray(11), byteArrayOf(0x01))
        }
    }

    @Test
    fun frameRejectsTooLongPeerId() {
        assertFailsWith<IllegalArgumentException> {
            GattPeerIdFraming.frame(ByteArray(13), byteArrayOf(0x01))
        }
    }

    // ── unframe() ────────────────────────────────────────────────

    @Test
    fun unframeExtractsPeerIdAndPayload() {
        val payload = byteArrayOf(0x05, 0x06, 0x07)
        val framed = GattPeerIdFraming.frame(peerId, payload)
        val result = GattPeerIdFraming.unframe(framed)
        assertNotNull(result)
        assertContentEquals(peerId, result.senderPeerId)
        assertContentEquals(payload, result.payload)
    }

    @Test
    fun unframeReturnsNullForDataShorterThanPrefix() {
        assertNull(GattPeerIdFraming.unframe(ByteArray(11)))
        assertNull(GattPeerIdFraming.unframe(ByteArray(0)))
    }

    @Test
    fun unframeReturnsNullForDataExactlyPrefixSize() {
        // Exactly 12 bytes = peer ID only, no payload → invalid
        assertNull(GattPeerIdFraming.unframe(ByteArray(12)))
    }

    @Test
    fun unframeWithSingleBytePayload() {
        val framed = GattPeerIdFraming.frame(peerId, byteArrayOf(0xFF.toByte()))
        val result = GattPeerIdFraming.unframe(framed)
        assertNotNull(result)
        assertContentEquals(peerId, result.senderPeerId)
        assertEquals(1, result.payload.size)
        assertEquals(0xFF.toByte(), result.payload[0])
    }

    // ── Round-trip ───────────────────────────────────────────────

    @Test
    fun roundTripPreservesPayloadExactly() {
        val rng = Random(42)
        repeat(100) {
            val id = rng.nextBytes(12)
            val payload = rng.nextBytes(rng.nextInt(1, 300))
            val framed = GattPeerIdFraming.frame(id, payload)
            val result = GattPeerIdFraming.unframe(framed)
            assertNotNull(result, "Round-trip should succeed for payload size ${payload.size}")
            assertContentEquals(id, result.senderPeerId)
            assertContentEquals(payload, result.payload)
        }
    }

    @Test
    fun differentPeerIdsProduceDifferentFrames() {
        val payload = byteArrayOf(0x42)
        val id1 = ByteArray(12) { 0x01 }
        val id2 = ByteArray(12) { 0x02 }
        val framed1 = GattPeerIdFraming.frame(id1, payload)
        val framed2 = GattPeerIdFraming.frame(id2, payload)
        assertTrue(!framed1.contentEquals(framed2), "Different peer IDs should produce different frames")
        // But payloads should be identical
        val r1 = GattPeerIdFraming.unframe(framed1)!!
        val r2 = GattPeerIdFraming.unframe(framed2)!!
        assertContentEquals(r1.payload, r2.payload)
    }

    // ── Frame isolation (no mutation) ────────────────────────────

    @Test
    fun frameDoesNotMutateInputs() {
        val originalId = peerId.copyOf()
        val originalPayload = byteArrayOf(0x01, 0x02, 0x03)
        val payloadCopy = originalPayload.copyOf()
        GattPeerIdFraming.frame(peerId, originalPayload)
        assertContentEquals(originalId, peerId, "frame() must not mutate peerId")
        assertContentEquals(payloadCopy, originalPayload, "frame() must not mutate payload")
    }

    @Test
    fun unframeDoesNotMutateInput() {
        val framed = GattPeerIdFraming.frame(peerId, byteArrayOf(0x01))
        val framedCopy = framed.copyOf()
        GattPeerIdFraming.unframe(framed)
        assertContentEquals(framedCopy, framed, "unframe() must not mutate input")
    }

    // ── Wire format golden vector ────────────────────────────────

    @Test
    fun goldenVectorMatchesExpectedBytes() {
        // Peer ID: 00 01 02 03 04 05 06 07 08 09 0a 0b
        // Payload: 0x00 (handshake type byte) + 0xDE 0xAD
        val id = ByteArray(12) { it.toByte() }
        val payload = byteArrayOf(0x00, 0xDE.toByte(), 0xAD.toByte())
        val framed = GattPeerIdFraming.frame(id, payload)

        val expected = byteArrayOf(
            0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, // peer ID bytes 0-7
            0x08, 0x09, 0x0A, 0x0B,                         // peer ID bytes 8-11
            0x00, 0xDE.toByte(), 0xAD.toByte()               // payload (type + data)
        )
        assertContentEquals(expected, framed, "Golden vector mismatch")

        val result = GattPeerIdFraming.unframe(framed)!!
        assertContentEquals(id, result.senderPeerId)
        assertContentEquals(payload, result.payload)
    }

    // ── PREFIX_SIZE constant ─────────────────────────────────────

    @Test
    fun prefixSizeIs12() {
        assertEquals(12, GattPeerIdFraming.PREFIX_SIZE)
    }

    // ── meshPeerId() ─────────────────────────────────────────────

    @Test
    fun meshPeerIdExtractsKeyHashFromAdvertisement() {
        val transport = TestStubTransport()
        // 16-byte advertisement payload: [4 bytes header][12 bytes key hash]
        val keyHash = ByteArray(12) { (it + 0x10).toByte() }
        val adv = ByteArray(16)
        keyHash.copyInto(adv, 4)
        transport.advertisementServiceData = adv

        val result = GattPeerIdFraming.meshPeerId(transport)
        assertContentEquals(keyHash, result, "Should extract bytes 4-15 from advertisement")
    }

    @Test
    fun meshPeerIdFallsBackToLocalPeerIdWhenNoAdvertisement() {
        val transport = TestStubTransport()
        transport.advertisementServiceData = ByteArray(0)
        val result = GattPeerIdFraming.meshPeerId(transport)
        assertContentEquals(transport.localPeerId, result, "Should fall back to localPeerId")
    }

    @Test
    fun meshPeerIdFallsBackForShortAdvertisement() {
        val transport = TestStubTransport()
        transport.advertisementServiceData = ByteArray(10) // too short (need >= 16)
        val result = GattPeerIdFraming.meshPeerId(transport)
        assertContentEquals(transport.localPeerId, result, "Should fall back for short adv data")
    }

    // ── List<Byte> ↔ ByteArray conversion (dbus-java compatibility) ───

    @Test
    fun frameAndUnframeViaListByteConversion() {
        // Simulates the JVM dbus-java path: frame() produces ByteArray,
        // which is sent as List<Byte> over D-Bus, received as List<Byte>,
        // converted back to ByteArray, then unframe()'d.
        val id = ByteArray(12) { (it + 0x20).toByte() }
        val payload = byteArrayOf(0x00, 0x42, 0x43) // handshake type + data
        val framed = GattPeerIdFraming.frame(id, payload)

        // Simulate dbus-java List<Byte> round-trip
        val asList: List<Byte> = framed.toList()
        val backToBytes = ByteArray(asList.size) { asList[it] }

        val result = GattPeerIdFraming.unframe(backToBytes)
        assertNotNull(result)
        assertContentEquals(id, result.senderPeerId, "Peer ID must survive List<Byte> conversion")
        assertContentEquals(payload, result.payload, "Payload must survive List<Byte> conversion")
    }

    @Test
    fun listByteConversionPreservesNegativeBytes() {
        // Byte values > 127 are negative in signed representation.
        // Ensure List<Byte> ↔ ByteArray preserves them.
        val id = ByteArray(12) { 0xFF.toByte() }
        val payload = byteArrayOf(0x80.toByte(), 0xFE.toByte(), 0x01)
        val framed = GattPeerIdFraming.frame(id, payload)

        val asList: List<Byte> = framed.toList()
        val backToBytes = ByteArray(asList.size) { asList[it] }

        val result = GattPeerIdFraming.unframe(backToBytes)
        assertNotNull(result)
        assertContentEquals(id, result.senderPeerId)
        assertContentEquals(payload, result.payload)
    }

    // ── Full meshPeerId framing round-trip ──────────────────

    @Test
    fun meshPeerIdFramingRoundTrip() {
        // Simulate a full send/receive cycle:
        // 1. Sender sets advertisementServiceData with key hash
        // 2. Sender frames data with meshPeerId
        // 3. Receiver unframes and gets the key hash as sender ID
        val senderTransport = TestStubTransport()
        val keyHash = ByteArray(12) { (it + 0xA0).toByte() }
        val adv = ByteArray(16)
        adv[0] = 0x10 // version byte
        keyHash.copyInto(adv, 4)
        senderTransport.advertisementServiceData = adv

        val meshId = GattPeerIdFraming.meshPeerId(senderTransport)
        assertContentEquals(keyHash, meshId, "meshPeerId should be the key hash")

        val payload = byteArrayOf(0x00, 0xDE.toByte(), 0xAD.toByte())
        val framed = GattPeerIdFraming.frame(meshId, payload)

        // Receiver side
        val result = GattPeerIdFraming.unframe(framed)
        assertNotNull(result)
        assertContentEquals(keyHash, result.senderPeerId, "Receiver should get sender's key hash")
        assertContentEquals(payload, result.payload)
    }

    @Test
    fun meshPeerIdDiffersFromLocalPeerId() {
        // Verify that meshPeerId is NOT the same as localPeerId
        // when advertisement data is set (they should differ because
        // localPeerId is random, meshPeerId is the crypto key hash).
        val transport = TestStubTransport()
        val keyHash = ByteArray(12) { (it + 0x50).toByte() }
        val adv = ByteArray(16)
        keyHash.copyInto(adv, 4)
        transport.advertisementServiceData = adv

        val meshId = GattPeerIdFraming.meshPeerId(transport)
        val localId = transport.localPeerId

        assertContentEquals(keyHash, meshId)
        assertTrue(
            !meshId.contentEquals(localId),
            "meshPeerId (key hash) must differ from localPeerId (random)"
        )
    }
}

/** Minimal stub for testing [GattPeerIdFraming.meshPeerId]. */
private class TestStubTransport : BleTransport {
    override val localPeerId: ByteArray = ByteArray(12) { it.toByte() }
    override var advertisementServiceData: ByteArray = ByteArray(0)
    override suspend fun startAdvertisingAndScanning() {}
    override suspend fun stopAll() {}
    override val advertisementEvents: Flow<AdvertisementEvent> = emptyFlow()
    override val peerLostEvents: Flow<PeerLostEvent> = emptyFlow()
    override suspend fun sendToPeer(peerId: ByteArray, data: ByteArray) {}
    override val incomingData: Flow<IncomingData> = emptyFlow()
}
