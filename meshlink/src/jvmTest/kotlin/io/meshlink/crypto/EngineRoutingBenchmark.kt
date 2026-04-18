package io.meshlink.crypto

import io.meshlink.config.MeshLinkConfig
import io.meshlink.delivery.DeliveryPipeline
import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.dispatch.InboundValidator
import io.meshlink.routing.DedupSet
import io.meshlink.routing.RoutingEngine
import io.meshlink.routing.RoutingTable
import io.meshlink.transfer.TransferEngine
import io.meshlink.util.AppIdFilter
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.RateLimitPolicy
import io.meshlink.wire.ChunkCodec
import io.meshlink.wire.MessagingCodec
import io.meshlink.wire.RoutingCodec
import kotlin.system.measureNanoTime
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Microbenchmarks for engine and routing hot paths. Run with:
 *   ./gradlew :meshlink:jvmTest --tests "*EngineRoutingBenchmark*"
 */
class EngineRoutingBenchmark {

    private val iterations: Int = System.getProperty("meshlink.test.iterations")?.toIntOrNull() ?: 10

    // ── Routing Table ───────────────────────────────────────────────

    @Test
    fun routingTableLookup() {
        val table = RoutingTable()
        // Populate with 50 destinations, 3 routes each
        for (d in 0 until 50) {
            val dest = ByteArrayKey(ByteArray(12) { (d * 3 + it).toByte() })
            for (r in 0 until 3) {
                val hop = ByteArrayKey(ByteArray(12) { (d * 10 + r * 3 + it).toByte() })
                table.addRoute(dest, hop, (r + 1).toDouble(), (d * 10).toUInt())
            }
        }
        val lookupDest = ByteArrayKey(ByteArray(12) { (25 * 3 + it).toByte() })
        // Warm up
        repeat(100) { table.bestRoute(lookupDest) }

        val innerIter = 1000
        val times = LongArray(iterations)
        for (i in 0 until iterations) {
            times[i] = measureNanoTime {
                repeat(innerIter) { table.bestRoute(lookupDest) }
            } / innerIter
        }
        report("RoutingTable.bestRoute (50 dests)", times)
    }

    @Test
    fun routingEngineResolveNextHop() {
        val localPeer = ByteArrayKey(ByteArray(12))
        val engine = RoutingEngine(localPeer, dedupCapacity = 10_000)

        // Add 30 direct neighbors
        for (i in 0 until 30) {
            val peerId = ByteArrayKey(ByteArray(12) { (i * 2 + it).toByte() })
            engine.presence.peerSeen(peerId)
        }
        // Add 50 multi-hop routes
        for (d in 0 until 50) {
            val dest = ByteArrayKey(ByteArray(12) { (100 + d * 3 + it).toByte() })
            val hop = ByteArrayKey(ByteArray(12) { (d % 30 * 2 + it).toByte() })
            engine.addRoute(dest, hop, 2.5, d.toUInt())
        }

        val target = ByteArrayKey(ByteArray(12) { (100 + 25 * 3 + it).toByte() })
        repeat(100) { engine.resolveNextHop(target) }

        val innerIter = 1000
        val times = LongArray(iterations)
        for (i in 0 until iterations) {
            times[i] = measureNanoTime {
                repeat(innerIter) { engine.resolveNextHop(target) }
            } / innerIter
        }
        report("RoutingEngine.resolveNextHop (50 routes)", times)
    }

    // ── Dedup Set ───────────────────────────────────────────────────

    @Test
    fun dedupSetInsertAndLookup() {
        var clock = 0L
        val dedup = DedupSet(capacity = 100_000, clock = { clock })

        // Pre-fill with 50K entries
        for (i in 0 until 50_000) {
            val key = ByteArrayKey(ByteArray(16) { ((i shr (it * 2)) and 0xFF).toByte() })
            dedup.tryInsert(key)
            clock += 1
        }

        val innerIter = 1000
        val times = LongArray(iterations)
        for (i in 0 until iterations) {
            times[i] = measureNanoTime {
                repeat(innerIter) { j ->
                    val key = ByteArrayKey(ByteArray(16) { (((50_000 + i * innerIter + j) shr (it * 2)) and 0xFF).toByte() })
                    dedup.tryInsert(key)
                    clock += 1
                }
            } / innerIter
        }
        report("DedupSet.tryInsert (50K prefill)", times)
    }

    // ── Transfer Engine ─────────────────────────────────────────────

    @Test
    fun transferEngineChunkReassembly() {
        var clock = 0L
        val engine = TransferEngine(clock = { clock })

        val chunkSize = 200
        val totalSize = 4000
        val totalChunks = (totalSize + chunkSize - 1) / chunkSize
        val chunkPayloads = (0 until totalChunks).map { seq ->
            ByteArray(chunkSize) { (seq * chunkSize + it).toByte() }
        }

        // Warm up
        repeat(3) { warmIdx ->
            val mid = ByteArrayKey(ByteArray(16) { (warmIdx * 16 + it).toByte() })
            for (seq in 0 until totalChunks) {
                engine.onChunkReceived(mid, seq, totalChunks, chunkPayloads[seq])
            }
        }

        val times = LongArray(iterations)
        for (i in 0 until iterations) {
            val mid = ByteArrayKey(ByteArray(16) { (100 + i * 16 + it).toByte() })
            times[i] = measureNanoTime {
                for (seq in 0 until totalChunks) {
                    engine.onChunkReceived(mid, seq, totalChunks, chunkPayloads[seq])
                }
            }
        }
        report("TransferEngine reassembly (4KB, ${totalChunks} chunks)", times)
    }

    // ── Wire Codec ──────────────────────────────────────────────────

    @Test
    fun wireCodecRoutedMessageEncodeDecode() {
        val messageId = ByteArray(16) { it.toByte() }
        val origin = ByteArray(12) { (it + 10).toByte() }
        val destination = ByteArray(12) { (it + 20).toByte() }
        val payload = ByteArray(128) { (it + 30).toByte() }
        val visited = listOf(ByteArray(12) { (it + 40).toByte() })

        // Warm up
        repeat(100) {
            val encoded = MessagingCodec.encodeRoutedMessage(
                messageId, origin, destination, 5u, visited, payload, 42u, 0
            )
            MessagingCodec.decodeRoutedMessage(encoded)
        }

        val innerIter = 1000
        val times = LongArray(iterations)
        for (i in 0 until iterations) {
            times[i] = measureNanoTime {
                repeat(innerIter) {
                    val encoded = MessagingCodec.encodeRoutedMessage(
                        messageId, origin, destination, 5u, visited, payload, 42u, 0
                    )
                    MessagingCodec.decodeRoutedMessage(encoded)
                }
            } / innerIter
        }
        report("RoutedMessage encode+decode (128B)", times)
    }

    @Test
    fun wireCodecChunkEncodeDecode() {
        val messageId = ByteArray(16) { it.toByte() }
        val payload = ByteArray(200) { it.toByte() }

        repeat(100) {
            val encoded = ChunkCodec.encodeChunk(messageId, 3u, 20u, payload)
            ChunkCodec.decodeChunk(encoded)
        }

        val innerIter = 1000
        val times = LongArray(iterations)
        for (i in 0 until iterations) {
            times[i] = measureNanoTime {
                repeat(innerIter) {
                    val encoded = ChunkCodec.encodeChunk(messageId, 3u, 20u, payload)
                    ChunkCodec.decodeChunk(encoded)
                }
            } / innerIter
        }
        report("Chunk encode+decode (200B)", times)
    }

    // ── Diagnostic Sink (lazy vs eager) ─────────────────────────────

    @Test
    fun diagnosticSinkLazyVsEager() {
        val sink = DiagnosticSink(enabled = false) // disabled = lazy avoids work

        val innerIter = 10_000
        // Eager (string always built)
        val eagerTimes = LongArray(iterations)
        for (i in 0 until iterations) {
            eagerTimes[i] = measureNanoTime {
                repeat(innerIter) { j ->
                    @Suppress("SimplifiableCallChain")
                    sink.emit(
                        io.meshlink.diagnostics.DiagnosticCode.TRANSPORT_MODE_CHANGED,
                        io.meshlink.diagnostics.Severity.INFO,
                        "dispatch: ${j}B from peer_${i}, type=0x${(j and 0xFF).toString(16)}"
                    )
                }
            } / innerIter
        }
        report("DiagnosticSink.emit (eager, disabled)", eagerTimes)

        // Lazy (string never built when disabled)
        val lazyTimes = LongArray(iterations)
        for (i in 0 until iterations) {
            lazyTimes[i] = measureNanoTime {
                repeat(innerIter) { j ->
                    sink.emit(
                        io.meshlink.diagnostics.DiagnosticCode.TRANSPORT_MODE_CHANGED,
                        io.meshlink.diagnostics.Severity.INFO,
                    ) { "dispatch: ${j}B from peer_${i}, type=0x${(j and 0xFF).toString(16)}" }
                }
            } / innerIter
        }
        report("DiagnosticSink.emit (lazy, disabled)", lazyTimes)

        // Lazy should be significantly faster when disabled
        val eagerMedian = eagerTimes.sorted()[eagerTimes.size / 2]
        val lazyMedian = lazyTimes.sorted()[lazyTimes.size / 2]
        println("  -> Lazy is ${eagerMedian.toDouble() / lazyMedian.coerceAtLeast(1)}x faster when disabled")
    }

    // ── Reporting ───────────────────────────────────────────────────

    private fun report(name: String, timesNanos: LongArray) {
        val sorted = timesNanos.sorted()
        val median = sorted[sorted.size / 2]
        val p95 = sorted[(sorted.size * 0.95).toInt().coerceAtMost(sorted.size - 1)]
        val min = sorted.first()
        val max = sorted.last()
        val avg = sorted.average()

        println(
            "BENCHMARK | %-45s | n=%-4d | median=%8s | p95=%8s | min=%8s | max=%8s | avg=%8s".format(
                name,
                timesNanos.size,
                formatNanos(median),
                formatNanos(p95),
                formatNanos(min),
                formatNanos(max),
                formatNanos(avg.toLong()),
            )
        )
        assertTrue(median > 0, "$name: median time should be positive")
    }

    private fun formatNanos(nanos: Long): String = when {
        nanos >= 1_000_000_000 -> "%.2fs".format(nanos / 1_000_000_000.0)
        nanos >= 1_000_000 -> "%.2fms".format(nanos / 1_000_000.0)
        nanos >= 1_000 -> "%.2fus".format(nanos / 1_000.0)
        else -> "${nanos}ns"
    }
}
