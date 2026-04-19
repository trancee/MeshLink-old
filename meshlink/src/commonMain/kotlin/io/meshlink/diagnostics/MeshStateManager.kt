package io.meshlink.diagnostics

import io.meshlink.config.MeshLinkConfig
import io.meshlink.crypto.SecurityEngine
import io.meshlink.delivery.DeliveryPipeline
import io.meshlink.model.MessageId
import io.meshlink.model.TransferFailure
import io.meshlink.power.PowerManager
import io.meshlink.power.ShedAction
import io.meshlink.routing.RoutingEngine
import io.meshlink.transfer.TransferEngine
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.DeliveryOutcome
import io.meshlink.util.PauseManager
import io.meshlink.util.toBytes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * All engine references needed by state management operations.
 * Passed as a single object to reduce constructor parameter count.
 */
internal data class MeshEngines(
    val routingEngine: RoutingEngine,
    val transferEngine: TransferEngine,
    val deliveryPipeline: DeliveryPipeline,
    val powerManager: PowerManager,
    val pauseManager: PauseManager,
    val securityEngine: SecurityEngine?,
)

/**
 * Owns all mesh state observation and lifecycle operations:
 * health snapshots, sweep/eviction, memory pressure shedding, and
 * engine state cleanup.
 *
 * Consolidates the former [SweepOperations] and [MeshHealthReporter]
 * into a single deep module with a clean boundary.
 */
internal class MeshStateManager(
    private val engines: MeshEngines,
    private val config: MeshLinkConfig,
    private val diagnosticSink: DiagnosticSink,
    private val clock: () -> Long,
    private val emitTransferFailure: (TransferFailure) -> Unit,
    private val sweepOutbound: (Long) -> Int = { 0 },
    private val clearOutbound: () -> Unit = {},
    private val healthThrottleMillis: Long = 500L,
) {

    // ── Health observation ───────────────────────────────────────

    private val _meshHealthFlow = MutableStateFlow(
        MeshHealthSnapshot(0, 0, 0, 0, engines.powerManager.currentMode, 0.0)
    )
    val meshHealthFlow: StateFlow<MeshHealthSnapshot> = _meshHealthFlow.asStateFlow()

    private var lastHealthUpdateMillis: Long = 0L

    fun emitHealthUpdate() {
        val now = clock()
        if (now - lastHealthUpdateMillis < healthThrottleMillis) return
        lastHealthUpdateMillis = now
        _meshHealthFlow.value = snapshot()
    }

    fun snapshot(): MeshHealthSnapshot {
        val te = engines.transferEngine
        val re = engines.routingEngine
        val outboundBytes = te.outboundBufferBytes()
        val inboundBytes = te.inboundBufferBytes()
        val usedBytes = outboundBytes + inboundBytes
        val utilPercent = if (config.bufferCapacity > 0) {
            (usedBytes * 100 / config.bufferCapacity).coerceIn(0, 100)
        } else {
            0
        }
        val cap = config.bufferCapacity.toFloat().coerceAtLeast(1f)
        return MeshHealthSnapshot(
            connectedPeers = re.connectedPeerCount,
            reachablePeers = re.peerCount,
            bufferUtilizationPercent = utilPercent,
            activeTransfers = te.outboundCount,
            powerMode = engines.powerManager.currentMode,
            avgRouteCost = re.avgCost(),
            relayBufferUtilization = (inboundBytes.toFloat() / cap).coerceIn(0f, 1f),
            ownBufferUtilization = (outboundBytes.toFloat() / cap).coerceIn(0f, 1f),
            relayQueueSize = engines.pauseManager.relayQueueSize,
        )
    }

    fun checkBufferPressure() {
        val te = engines.transferEngine
        val usedBytes = (te.outboundBufferBytes() + te.inboundBufferBytes()).toLong()
        if (engines.powerManager.shouldWarnBufferPressure(usedBytes, config.bufferCapacity.toLong())) {
            val utilPercent = usedBytes * 100 / config.bufferCapacity
            diagnosticSink.emit(
                DiagnosticCode.BUFFER_PRESSURE,
                Severity.WARN,
            ) { "utilization=$utilPercent%, used=$usedBytes, capacity=${config.bufferCapacity}" }
        }
    }

    // ── State sweeps ────────────────────────────────────────────

    fun sweep(seenPeers: Set<String>): Set<String> {
        val seenKeys = seenPeers.map { ByteArrayKey(it.toBytes()) }.toSet()
        val presenceEvicted = engines.routingEngine.sweepPresence(seenKeys)
        for (peerId in presenceEvicted) {
            diagnosticSink.emit(DiagnosticCode.PEER_PRESENCE_EVICTED, Severity.INFO) { "peerId=$peerId" }
        }
        // Sweep bounded-state caches
        engines.deliveryPipeline.sweepTombstones()
        engines.deliveryPipeline.sweepReversePaths(config.tombstoneWindowMillis * 2)
        engines.deliveryPipeline.sweepInboundRateCounts()
        engines.deliveryPipeline.sweepResolvedDeliveryStates()
        return presenceEvicted.map { it.toString() }.toSet()
    }

    fun sweepStaleTransfers(maxAgeMillis: Long): Int = sweepOutbound(maxAgeMillis)

    fun sweepStaleReassemblies(maxAgeMillis: Long): Int =
        engines.transferEngine.sweepStaleInbound(maxAgeMillis).size

    fun sweepExpiredPendingMessages(): Int {
        val expired = engines.deliveryPipeline.sweepExpiredPending(config.pendingMessageTtlMillis)
        for (msg in expired) {
            emitTransferFailure(
                TransferFailure(MessageId.fromBytes(msg.messageId), DeliveryOutcome.FAILED_DELIVERY_TIMEOUT)
            )
            diagnosticSink.emit(
                DiagnosticCode.DELIVERY_TIMEOUT,
                Severity.WARN,
                "pending message expired: messageId=${msg.messageId.joinToString("") {
                    it.toInt().and(0xFF).toString(16).padStart(2, '0')
                }}",
            )
        }
        return expired.size
    }

    fun shedMemoryPressure(): List<String> {
        val health = snapshot()
        val results = engines.powerManager.shedMemoryPressure(
            health.bufferUtilizationPercent,
            engines.transferEngine.inboundCount,
            engines.routingEngine.dedupSize,
            engines.routingEngine.peerCount,
        )
        if (results.isEmpty()) return emptyList()
        val actions = mutableListOf<String>()
        for (result in results) {
            when (result.action) {
                ShedAction.RELAY_BUFFERS_CLEARED -> {
                    engines.transferEngine.clearAll()
                    val relayCount = engines.pauseManager.relayQueueSize
                    engines.pauseManager.clear()
                    actions.add("Cleared ${result.count} relay buffers, $relayCount queued relays")
                }
                ShedAction.DEDUP_TRIMMED -> {
                    engines.routingEngine.clearDedup()
                    actions.add("Trimmed ${result.count} dedup entries")
                }
                ShedAction.CONNECTIONS_DROPPED -> {
                    actions.add("Would drop ${result.count} connections")
                }
            }
        }
        if (actions.isNotEmpty()) {
            diagnosticSink.emit(DiagnosticCode.MEMORY_PRESSURE, Severity.WARN) { "actions=$actions" }
        }
        return actions
    }

    // ── Lifecycle ───────────────────────────────────────────────

    fun clearAll() {
        engines.transferEngine.clearAll()
        clearOutbound()
        engines.routingEngine.clear()
        engines.pauseManager.clear()
        engines.deliveryPipeline.clear()
        engines.securityEngine?.clear()
        resetThrottle()
    }

    fun resetThrottle() {
        lastHealthUpdateMillis = 0L
    }
}
