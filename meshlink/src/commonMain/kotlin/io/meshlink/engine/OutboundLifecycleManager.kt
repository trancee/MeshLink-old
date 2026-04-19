package io.meshlink.engine

import io.meshlink.delivery.DeliveryPipeline
import io.meshlink.diagnostics.DiagnosticCode
import io.meshlink.diagnostics.DiagnosticSink
import io.meshlink.diagnostics.Severity
import io.meshlink.dispatch.OutboundTracker
import io.meshlink.model.MessageId
import io.meshlink.model.TransferFailure
import io.meshlink.routing.RoutingEngine
import io.meshlink.transfer.TransferEngine
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.DeliveryOutcome
import kotlinx.coroutines.flow.MutableSharedFlow

private const val NEXTHOP_UNRELIABLE_THRESHOLD = 0.5
private const val NEXTHOP_MIN_SAMPLES = 3

/**
 * Manages the lifecycle of outbound transfers: failure on stop, stale sweep,
 * and clear. Extracted from [MeshEngine] to reduce class size.
 */
internal class OutboundLifecycleManager(
    private val outboundTracker: OutboundTracker,
    private val transferEngine: TransferEngine,
    private val routingEngine: RoutingEngine,
    private val deliveryPipeline: DeliveryPipeline,
    private val diagnosticSink: DiagnosticSink,
    private val transferFailures: MutableSharedFlow<TransferFailure>,
) {
    /**
     * Fail all tracked outbound sends with delivery timeout.
     * Called during stop to clean up in-flight transfers.
     * Returns the number of failures recorded.
     */
    fun failAllOutbound(): Int {
        val keys = outboundTracker.allRecipientKeys()
        var count = 0
        for (key in keys) {
            if (deliveryPipeline.recordFailure(key, DeliveryOutcome.FAILED_DELIVERY_TIMEOUT)) {
                transferFailures.tryEmit(
                    TransferFailure(MessageId.fromBytes(key.bytes), DeliveryOutcome.FAILED_DELIVERY_TIMEOUT)
                )
                count++
            }
        }
        return count
    }

    /**
     * Sweep stale outbound transfers older than [maxAgeMillis].
     * Cleans up outbound tracker, records next-hop failures, and emits
     * diagnostics for unreliable relays. Returns the number swept.
     */
    fun sweepStaleOutbound(maxAgeMillis: Long): Int {
        val staleKeys = transferEngine.sweepStaleOutbound(maxAgeMillis)
        for (key in staleKeys) {
            outboundTracker.removeRecipient(key)
            outboundTracker.removeNextHop(key)?.let { nextHop ->
                routingEngine.recordNextHopFailure(nextHop)
                if (routingEngine.nextHopFailureRate(nextHop) > NEXTHOP_UNRELIABLE_THRESHOLD &&
                    routingEngine.nextHopFailureCount(nextHop) >= NEXTHOP_MIN_SAMPLES
                ) {
                    diagnosticSink.emit(
                        DiagnosticCode.NEXTHOP_UNRELIABLE,
                        Severity.WARN,
                    ) {
                        "nextHop=$nextHop, failureRate=" +
                            "${((routingEngine.nextHopFailureRate(nextHop) * 100).toInt())}%"
                    }
                }
            }
            if (deliveryPipeline.recordFailure(key, DeliveryOutcome.FAILED_ACK_TIMEOUT)) {
                transferFailures.tryEmit(
                    TransferFailure(MessageId.fromBytes(key.bytes), DeliveryOutcome.FAILED_ACK_TIMEOUT)
                )
            }
        }
        return staleKeys.size
    }

    /** Clear all outbound tracking state. Called during lifecycle cleanup. */
    fun clearOutbound() {
        outboundTracker.clear()
    }

    /** Returns the set of all tracked outbound message keys. */
    fun outboundRecipientKeys(): Set<ByteArrayKey> = outboundTracker.allRecipientKeys()

    /** Returns the recipient peer ID for a tracked outbound message, or null. */
    fun outboundRecipient(key: ByteArrayKey): ByteArray? = outboundTracker.recipient(key)
}
