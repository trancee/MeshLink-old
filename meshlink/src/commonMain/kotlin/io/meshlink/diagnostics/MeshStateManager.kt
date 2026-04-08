package io.meshlink.diagnostics

import io.meshlink.config.MeshLinkConfig
import io.meshlink.crypto.SecurityEngine
import io.meshlink.delivery.DeliveryPipeline
import io.meshlink.dispatch.OutboundTracker
import io.meshlink.model.MessageId
import io.meshlink.model.TransferFailure
import io.meshlink.power.PowerCoordinator
import io.meshlink.power.ShedAction
import io.meshlink.routing.RoutingEngine
import io.meshlink.transfer.TransferEngine
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.DeliveryOutcome
import io.meshlink.util.PauseManager
import io.meshlink.util.toBytes
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val NEXTHOP_UNRELIABLE_THRESHOLD = 0.5
private const val NEXTHOP_MIN_SAMPLES = 3

/**
 * All engine references needed by state management operations.
 * Passed as a single object to reduce constructor parameter count.
 */
internal data class MeshEngines(
    val routingEngine: RoutingEngine,
    val transferEngine: TransferEngine,
    val outboundTracker: OutboundTracker,
    val deliveryPipeline: DeliveryPipeline,
    val powerCoordinator: PowerCoordinator,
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
    private val transferFailures: MutableSharedFlow<TransferFailure>,
    private val healthThrottleMillis: Long = 500L,
) {

    // ── Health observation ───────────────────────────────────────

    private val _meshHealthFlow = MutableStateFlow(
        MeshHealthSnapshot(0, 0, 0, 0, engines.powerCoordinator.currentMode, 0.0)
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
            connectedPeers = re.peerCount,
            reachablePeers = re.connectedPeerCount,
            bufferUtilizationPercent = utilPercent,
            activeTransfers = te.outboundCount,
            powerMode = engines.powerCoordinator.currentMode,
            avgRouteCost = re.avgCost(),
            relayBufferUtilization = (inboundBytes.toFloat() / cap).coerceIn(0f, 1f),
            ownBufferUtilization = (outboundBytes.toFloat() / cap).coerceIn(0f, 1f),
            relayQueueSize = engines.pauseManager.relayQueueSize,
        )
    }

    fun checkBufferPressure() {
        val te = engines.transferEngine
        val usedBytes = (te.outboundBufferBytes() + te.inboundBufferBytes()).toLong()
        if (engines.powerCoordinator.shouldWarnBufferPressure(usedBytes, config.bufferCapacity.toLong())) {
            val utilPercent = usedBytes * 100 / config.bufferCapacity
            diagnosticSink.emit(
                DiagnosticCode.BUFFER_PRESSURE,
                Severity.WARN,
                "utilization=$utilPercent%, used=$usedBytes, capacity=${config.bufferCapacity}"
            )
        }
    }

    // ── State sweeps ────────────────────────────────────────────

    fun sweep(seenPeers: Set<String>): Set<String> {
        val seenKeys = seenPeers.map { ByteArrayKey(it.toBytes()) }.toSet()
        val presenceEvicted = engines.routingEngine.sweepPresence(seenKeys)
        for (peerId in presenceEvicted) {
            diagnosticSink.emit(DiagnosticCode.PEER_PRESENCE_EVICTED, Severity.INFO, "peerId=$peerId")
        }
        return presenceEvicted.map { it.toString() }.toSet()
    }

    fun sweepStaleTransfers(maxAgeMillis: Long): Int {
        val staleKeys = engines.transferEngine.sweepStaleOutbound(maxAgeMillis)
        for (key in staleKeys) {
            engines.outboundTracker.removeRecipient(key)
            engines.outboundTracker.removeNextHop(key)?.let { nextHop ->
                engines.routingEngine.recordNextHopFailure(nextHop)
                if (engines.routingEngine.nextHopFailureRate(nextHop) > NEXTHOP_UNRELIABLE_THRESHOLD &&
                    engines.routingEngine.nextHopFailureCount(nextHop) >= NEXTHOP_MIN_SAMPLES
                ) {
                    diagnosticSink.emit(
                        DiagnosticCode.NEXTHOP_UNRELIABLE,
                        Severity.WARN,
                        "nextHop=$nextHop, failureRate=" +
                            "${((engines.routingEngine.nextHopFailureRate(nextHop) * 100).toInt())}%"
                    )
                }
            }
            if (engines.deliveryPipeline.recordFailure(key, DeliveryOutcome.FAILED_ACK_TIMEOUT)) {
                transferFailures.tryEmit(
                    TransferFailure(MessageId.fromBytes(key.bytes), DeliveryOutcome.FAILED_ACK_TIMEOUT)
                )
            }
        }
        return staleKeys.size
    }

    fun sweepStaleReassemblies(maxAgeMillis: Long): Int =
        engines.transferEngine.sweepStaleInbound(maxAgeMillis).size

    fun sweepExpiredPendingMessages(): Int {
        val expired = engines.deliveryPipeline.sweepExpiredPending(config.pendingMessageTtlMillis)
        repeat(expired) {
            transferFailures.tryEmit(
                TransferFailure(MessageId.random(), DeliveryOutcome.FAILED_DELIVERY_TIMEOUT)
            )
        }
        return expired
    }

    fun shedMemoryPressure(): List<String> {
        val health = snapshot()
        val level = engines.powerCoordinator.evaluatePressure(health.bufferUtilizationPercent)
            ?: return emptyList()
        val results = engines.powerCoordinator.computeShedActions(
            level,
            engines.transferEngine.inboundCount,
            engines.routingEngine.dedupSize,
            engines.routingEngine.peerCount,
        )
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
            diagnosticSink.emit(DiagnosticCode.MEMORY_PRESSURE, Severity.WARN, "level=$level, actions=$actions")
        }
        return actions
    }

    // ── Lifecycle ───────────────────────────────────────────────

    fun clearAll() {
        engines.transferEngine.clearAll()
        engines.outboundTracker.clear()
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
