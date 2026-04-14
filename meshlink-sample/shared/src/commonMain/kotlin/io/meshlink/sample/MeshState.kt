package io.meshlink.sample

/** Immutable snapshot of all mesh app state — single source of truth. */
data class MeshState(
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val bluetoothAvailable: Boolean = false,
    val localPeerIdHex: String = "",
    val localPublicKeyHex: String? = null,
    val eventLog: List<LogEntry> = emptyList(),
    val health: HealthSnapshot? = null,
    val peers: List<PeerSnapshot> = emptyList(),
    val activeTransfers: List<TransferSnapshot> = emptyList(),
    val configSummary: ConfigSnapshot = ConfigSnapshot(),
    val currentPreset: String = "smallPayloadLowLatency"
)

/** A timestamped log entry. */
data class LogEntry(
    val timestampMs: Long,
    val tag: String,
    val message: String
)

/** Snapshot of a single peer's state. */
data class PeerSnapshot(
    val idHex: String,
    val presenceState: String,
    val isDirect: Boolean,
    val routeNextHop: String?,
    val routeCost: Double?,
    val routeSeqNum: UInt?,
    val publicKeyHex: String?,
    val failureRate: Double,
    val failureCount: Int
)

/** Snapshot of mesh health metrics. */
data class HealthSnapshot(
    val connectedPeers: Int,
    val reachablePeers: Int,
    val powerMode: String,
    val activeTransfers: Int,
    val bufferPercent: Int,
    val ownBufferUtil: Double,
    val relayBufferUtil: Double,
    val relayQueueSize: Int,
    val avgRouteCost: Double
)

/** Snapshot of a single in-flight transfer. */
data class TransferSnapshot(
    val messageIdHex: String,
    val label: String,
    val fraction: Float,
    val isComplete: Boolean = false,
    val isFailed: Boolean = false,
    val failureReason: String? = null
)

/** Snapshot of the active configuration. */
data class ConfigSnapshot(
    val maxMessageSize: Int = 0,
    val bufferCapacity: Int = 0,
    val mtu: Int = 0,
    val maxHops: Int = 0,
    val broadcastTtl: Int = 0,
    val diagnosticsEnabled: Boolean = false
)
