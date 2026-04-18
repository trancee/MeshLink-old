package io.meshlink.wire

import kotlin.random.Random
import kotlin.test.Test

/**
 * Fuzz tests for all MeshLink wire-format parsers.
 *
 * Each decoder is fed 10,000+ random byte arrays.  Only [IllegalArgumentException]
 * (thrown by `require()`) is caught — any other throwable (e.g.
 * [IndexOutOfBoundsException]) propagates and fails the test, exposing a parser bug.
 */
class WireFormatFuzzTest {

    private val rng = Random(seed = 42)
    private val iterations = 10_000

    // --- helpers --------------------------------------------------------

    private fun randomBytes(maxSize: Int = 512): ByteArray {
        val size = rng.nextInt(0, maxSize + 1)
        return ByteArray(size) { rng.nextInt(256).toByte() }
    }

    /** Random buffer whose first byte is forced to [typeByte]. */
    private fun randomBytesWithType(typeByte: Byte, maxSize: Int = 512): ByteArray {
        val buf = randomBytes(maxSize)
        if (buf.isEmpty()) return buf
        buf[0] = typeByte
        return buf
    }

    // --- per-decoder fuzz tests -----------------------------------------

    @Test
    fun fuzz_decodeHandshake_never_crashes() {
        repeat(iterations) {
            try {
                ControlCodec.decodeHandshake(randomBytes())
            } catch (_: IllegalArgumentException) { }
        }
        // Targeted: correct type but truncated / bad step
        repeat(iterations) {
            try {
                ControlCodec.decodeHandshake(randomBytesWithType(WireConstants.TYPE_HANDSHAKE, maxSize = 8))
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test
    fun fuzz_decodeChunk_never_crashes() {
        repeat(iterations) {
            try {
                ChunkCodec.decodeChunk(randomBytes())
            } catch (_: IllegalArgumentException) { }
        }
        repeat(iterations) {
            try {
                ChunkCodec.decodeChunk(randomBytesWithType(WireConstants.TYPE_CHUNK))
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test
    fun fuzz_decodeChunkAck_never_crashes() {
        repeat(iterations) {
            try {
                ChunkCodec.decodeChunkAck(randomBytes())
            } catch (_: IllegalArgumentException) { }
        }
        repeat(iterations) {
            try {
                ChunkCodec.decodeChunkAck(randomBytesWithType(WireConstants.TYPE_CHUNK_ACK))
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test
    fun fuzz_decodeRoutedMessage_never_crashes() {
        repeat(iterations) {
            try {
                MessagingCodec.decodeRoutedMessage(randomBytes())
            } catch (_: IllegalArgumentException) { }
        }
        // Targeted: correct type, random visitedCount can cause OOB
        repeat(iterations) {
            try {
                MessagingCodec.decodeRoutedMessage(randomBytesWithType(WireConstants.TYPE_ROUTED_MESSAGE))
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test
    fun fuzz_decodeBroadcast_never_crashes() {
        repeat(iterations) {
            try {
                MessagingCodec.decodeBroadcast(randomBytes())
            } catch (_: IllegalArgumentException) { }
        }
        // Targeted: correct type, random sigLen can cause OOB
        repeat(iterations) {
            try {
                MessagingCodec.decodeBroadcast(randomBytesWithType(WireConstants.TYPE_BROADCAST))
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test
    fun fuzz_decodeDeliveryAck_never_crashes() {
        repeat(iterations) {
            try {
                MessagingCodec.decodeDeliveryAck(randomBytes())
            } catch (_: IllegalArgumentException) { }
        }
        repeat(iterations) {
            try {
                MessagingCodec.decodeDeliveryAck(randomBytesWithType(WireConstants.TYPE_DELIVERY_ACK))
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test
    fun fuzz_decodeResumeRequest_never_crashes() {
        repeat(iterations) {
            try {
                ControlCodec.decodeResumeRequest(randomBytes())
            } catch (_: IllegalArgumentException) { }
        }
        repeat(iterations) {
            try {
                ControlCodec.decodeResumeRequest(randomBytesWithType(WireConstants.TYPE_RESUME_REQUEST, maxSize = 30))
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test
    fun fuzz_decodeKeepalive_never_crashes() {
        repeat(iterations) {
            try {
                ControlCodec.decodeKeepalive(randomBytes())
            } catch (_: IllegalArgumentException) { }
        }
        repeat(iterations) {
            try {
                ControlCodec.decodeKeepalive(randomBytesWithType(WireConstants.TYPE_KEEPALIVE, maxSize = 20))
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test
    fun fuzz_decodeNack_never_crashes() {
        repeat(iterations) {
            try {
                ControlCodec.decodeNack(randomBytes())
            } catch (_: IllegalArgumentException) { }
        }
        repeat(iterations) {
            try {
                ControlCodec.decodeNack(randomBytesWithType(WireConstants.TYPE_NACK, maxSize = 24))
            } catch (_: IllegalArgumentException) { }
        }
    }
    @Test
    fun fuzz_advertisementDecode_never_crashes() {
        repeat(iterations) {
            try {
                AdvertisementCodec.decode(randomBytes())
            } catch (_: IllegalArgumentException) { }
        }
    }

    // --- edge-case battery (empty, single-byte, exact boundary) ---------

    @Test
    fun edge_emptyAndSingleByte_never_crashes() {
        val decoders: List<(ByteArray) -> Any> = listOf(
            ControlCodec::decodeHandshake,
            ChunkCodec::decodeChunk,
            ChunkCodec::decodeChunkAck,
            MessagingCodec::decodeRoutedMessage,
            MessagingCodec::decodeBroadcast,
            MessagingCodec::decodeDeliveryAck,
            ControlCodec::decodeResumeRequest,
            ControlCodec::decodeKeepalive,
            ControlCodec::decodeNack,
            AdvertisementCodec::decode,
        )
        for (decoder in decoders) {
            for (input in listOf(ByteArray(0), byteArrayOf(0), byteArrayOf(-1))) {
                try {
                    decoder(input)
                } catch (_: IllegalArgumentException) { }
            }
        }
    }

    // --- type-dispatch fuzz test ----------------------------------------

    @Test
    fun fuzz_randomTypeDispatch_never_crashes() {
        repeat(iterations) {
            val data = randomBytes()
            if (data.isEmpty()) return@repeat
            try {
                when (data[0]) {
                    WireConstants.TYPE_BROADCAST      -> MessagingCodec.decodeBroadcast(data)
                    WireConstants.TYPE_HANDSHAKE       -> ControlCodec.decodeHandshake(data)
                    WireConstants.TYPE_CHUNK           -> ChunkCodec.decodeChunk(data)
                    WireConstants.TYPE_CHUNK_ACK       -> ChunkCodec.decodeChunkAck(data)
                    WireConstants.TYPE_ROUTED_MESSAGE  -> MessagingCodec.decodeRoutedMessage(data)
                    WireConstants.TYPE_DELIVERY_ACK    -> MessagingCodec.decodeDeliveryAck(data)
                    WireConstants.TYPE_RESUME_REQUEST  -> ControlCodec.decodeResumeRequest(data)
                    WireConstants.TYPE_KEEPALIVE       -> ControlCodec.decodeKeepalive(data)
                    WireConstants.TYPE_NACK            -> ControlCodec.decodeNack(data)
                    else -> { /* unknown type — nothing to dispatch */ }
                }
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test
    fun fuzz_decodeHello_never_crashes() {
        repeat(iterations) {
            try {
                RoutingCodec.decodeHello(randomBytes())
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test
    fun fuzz_decodeUpdate_never_crashes() {
        repeat(iterations) {
            try {
                RoutingCodec.decodeUpdate(randomBytes())
            } catch (_: IllegalArgumentException) { }
        }
    }
}
