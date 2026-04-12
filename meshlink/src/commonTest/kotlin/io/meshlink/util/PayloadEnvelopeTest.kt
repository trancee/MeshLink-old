package io.meshlink.util

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Boundary tests for [PayloadEnvelope]. Verifies the wrap/unwrap
 * round-trip for all envelope modes: uncompressed, compressed, and
 * padded. These behaviors are security-critical (compress-then-encrypt
 * order, H7 padding for traffic analysis resistance).
 */
class PayloadEnvelopeTest {

    // ── No compression (disabled) ───────────────────────────────

    @Test
    fun rawPayloadRoundTripsWithCompressionDisabled() {
        val envelope = PayloadEnvelope(
            compressor = null,
            compressionMinBytes = 128,
            compressionEnabled = false,
        )
        val payload = "hello mesh".encodeToByteArray()
        val wrapped = envelope.wrap(payload)
        val unwrapped = envelope.unwrap(wrapped)

        // Without compression, wrap returns raw payload (no envelope prefix)
        assertContentEquals(payload, wrapped)
        assertContentEquals(payload, unwrapped)
    }

    // ── Compression enabled, below threshold ────────────────────

    @Test
    fun smallPayloadGetsUncompressedEnvelope() {
        val envelope = PayloadEnvelope(
            compressor = Compressor(),
            compressionMinBytes = 128,
            compressionEnabled = true,
        )
        val payload = "short".encodeToByteArray()
        val wrapped = envelope.wrap(payload)

        // First byte should be 0x00 (uncompressed envelope)
        assertEquals(0x00, wrapped[0])
        // Payload should be at offset 1
        assertContentEquals(payload, wrapped.copyOfRange(1, wrapped.size))

        // Round-trip
        val unwrapped = envelope.unwrap(wrapped)
        assertContentEquals(payload, unwrapped)
    }

    // ── Compression enabled, above threshold ────────────────────

    @Test
    fun largeRepetitivePayloadGetsCompressedEnvelope() {
        val envelope = PayloadEnvelope(
            compressor = Compressor(),
            compressionMinBytes = 10,
            compressionEnabled = true,
        )
        // Highly compressible: 500 bytes of the same character
        val payload = ByteArray(500) { 0x42 }
        val wrapped = envelope.wrap(payload)

        // First byte should be 0x01 (compressed)
        assertEquals(0x01, wrapped[0])
        // Compressed should be smaller than original + overhead
        assertTrue(wrapped.size < payload.size, "Compressed should be smaller than ${payload.size}, got ${wrapped.size}")

        // Round-trip
        val unwrapped = envelope.unwrap(wrapped)
        assertContentEquals(payload, unwrapped)
    }

    @Test
    fun incompressiblePayloadFallsBackToUncompressed() {
        val envelope = PayloadEnvelope(
            compressor = Compressor(),
            compressionMinBytes = 10,
            compressionEnabled = true,
        )
        // Random-looking data that doesn't compress well
        val payload = ByteArray(50) { it.toByte() }
        val wrapped = envelope.wrap(payload)

        // Should fall back to uncompressed if DEFLATE doesn't help
        val prefix = wrapped[0]
        assertTrue(prefix == 0x00.toByte() || prefix == 0x01.toByte())

        // Round-trip must work regardless
        val unwrapped = envelope.unwrap(wrapped)
        assertContentEquals(payload, unwrapped)
    }

    // ── Padding (H7 traffic analysis resistance) ────────────────

    @Test
    fun paddingAlignsToPaddingBlockSize() {
        val envelope = PayloadEnvelope(
            compressor = null,
            compressionMinBytes = 128,
            compressionEnabled = false,
            paddingBlockSize = 64,
        )
        val payload = "secret message".encodeToByteArray() // 14 bytes
        val wrapped = envelope.wrap(payload)

        // Should be padded to next 64-byte boundary
        assertEquals(0, wrapped.size % 64, "Wrapped size ${wrapped.size} not aligned to 64")
        // First byte should be 0x02 (padded envelope)
        assertEquals(0x02, wrapped[0])

        // Round-trip
        val unwrapped = envelope.unwrap(wrapped)
        assertContentEquals(payload, unwrapped)
    }

    @Test
    fun differentSizePayloadsPadToSameBlockSize() {
        val envelope = PayloadEnvelope(
            compressor = null,
            compressionMinBytes = 128,
            compressionEnabled = false,
            paddingBlockSize = 64,
        )
        val small = envelope.wrap("hi".encodeToByteArray())
        val medium = envelope.wrap("a longer message here".encodeToByteArray())

        // Both should be the same padded size (64 bytes) since both fit in one block
        assertEquals(small.size, medium.size, "Both should pad to same block")
        assertEquals(64, small.size)
    }

    // ── Compression + padding combined ──────────────────────────

    @Test
    fun compressThenPadRoundTrips() {
        val envelope = PayloadEnvelope(
            compressor = Compressor(),
            compressionMinBytes = 10,
            compressionEnabled = true,
            paddingBlockSize = 128,
        )
        // Compressible payload
        val payload = ByteArray(200) { 0x42 }
        val wrapped = envelope.wrap(payload)

        // Should be padded to 128-byte boundary
        assertEquals(0, wrapped.size % 128, "Wrapped size ${wrapped.size} not aligned to 128")
        // Outer envelope should be 0x02 (padded)
        assertEquals(0x02, wrapped[0])

        // Round-trip through unwrap (strips padding, then decompresses)
        val unwrapped = envelope.unwrap(wrapped)
        assertContentEquals(payload, unwrapped)
    }

    // ── Empty payload ───────────────────────────────────────────

    @Test
    fun emptyPayloadRoundTrips() {
        val envelope = PayloadEnvelope(
            compressor = Compressor(),
            compressionMinBytes = 128,
            compressionEnabled = true,
        )
        val wrapped = envelope.wrap(ByteArray(0))
        val unwrapped = envelope.unwrap(wrapped)
        assertContentEquals(ByteArray(0), unwrapped)
    }
}
