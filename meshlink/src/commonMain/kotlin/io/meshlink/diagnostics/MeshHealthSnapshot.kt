package io.meshlink.diagnostics

import io.meshlink.power.PowerMode
import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName

/**
 * Point-in-time snapshot of mesh network health.
 *
 * Emitted periodically via [MeshLinkApi.meshHealthFlow] and returned
 * by [MeshLinkApi.meshHealth] for on-demand diagnostics.
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName("MeshLinkHealthSnapshot")
data class MeshHealthSnapshot(
    /** Number of peers with an active BLE connection. */
    val connectedPeers: Int,
    /** Number of peers reachable via direct or routed paths. */
    val reachablePeers: Int,
    /** Outbound buffer usage as a percentage (0–100). */
    val bufferUtilizationPercent: Int,
    /** Number of chunked transfers currently in progress. */
    val activeTransfers: Int,
    /** Current power management mode. */
    val powerMode: PowerMode,
    /** Average composite route cost across all known routes. */
    val avgRouteCost: Double = 0.0,
    /** Relay buffer usage as a fraction (0.0–1.0). */
    val relayBufferUtilization: Float = 0f,
    /** Own outbound buffer usage as a fraction (0.0–1.0). */
    val ownBufferUtilization: Float = 0f,
    /** Number of messages queued for relay. */
    val relayQueueSize: Int = 0,
)
