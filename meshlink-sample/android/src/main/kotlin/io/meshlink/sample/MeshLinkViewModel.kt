package io.meshlink.sample

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.meshlink.config.MeshLinkConfig
import io.meshlink.crypto.CryptoProvider
import io.meshlink.transport.AndroidBleTransport
import io.meshlink.transport.AndroidL2capChannel
import io.meshlink.util.monotonicMillis
import io.meshlink.diagnostics.DiagnosticEvent
import io.meshlink.diagnostics.MeshHealthSnapshot
import io.meshlink.diagnostics.Severity
import io.meshlink.model.KeyChangeEvent
import io.meshlink.model.PeerDetail
import io.meshlink.power.PowerMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Lightweight descriptor of a discovered peer for the mesh visualizer. */
data class PeerInfo(
    val id: String,
    val rssi: Int,
    val lastSeen: Long,
    val firstSeen: Long
)

/** Represents a received file attachment. */
data class ReceivedFile(
    val senderHex: String,
    val fileName: String,
    val data: ByteArray,
    val receivedAt: Long = monotonicMillis()
)

class MeshLinkViewModel(application: Application) : AndroidViewModel(application) {

    private val transport = AndroidBleTransport(application)
    private val crypto = CryptoProvider()
    private val l2capPsm = transport.startL2capServer()

    private val controller = MeshController(
        transportFactory = { transport },
        initialConfig = MeshLinkConfig.smallPayloadLowLatency { diagnosticsEnabled = true },
        crypto = crypto,
        l2capChannelFactory = { peerId, psm ->
            val device = transport.resolveBluetoothDevice(peerId) ?: return@MeshController null
            AndroidL2capChannel.connect(device, psm, viewModelScope)
        },
        localL2capPsm = { l2capPsm }
    )

    private val _currentPreset = MutableStateFlow(ConfigPreset.CHAT)
    val currentPreset: StateFlow<ConfigPreset> = _currentPreset.asStateFlow()

    // ── UI State (derived from controller + Android-specific) ───

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    private val _health = MutableStateFlow(MeshHealthSnapshot(0, 0, 0, 0, PowerMode.BALANCED))
    val health: StateFlow<MeshHealthSnapshot> = _health.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _isPaused = MutableStateFlow(false)
    val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

    private val _startTime = MutableStateFlow(0L)
    val startTime: StateFlow<Long> = _startTime.asStateFlow()

    private val _discoveredPeers = MutableStateFlow<List<PeerInfo>>(emptyList())
    val discoveredPeers: StateFlow<List<PeerInfo>> = _discoveredPeers.asStateFlow()

    private val _diagnosticEvents = MutableStateFlow<List<DiagnosticEvent>>(emptyList())
    val diagnosticEvents: StateFlow<List<DiagnosticEvent>> = _diagnosticEvents.asStateFlow()

    private val _severityFilter = MutableStateFlow<Severity?>(null)
    val severityFilter: StateFlow<Severity?> = _severityFilter.asStateFlow()

    private val _selectedPeerId = MutableStateFlow<String?>(null)
    val selectedPeerId: StateFlow<String?> = _selectedPeerId.asStateFlow()

    private val _activeTransfers = MutableStateFlow<List<TransferSnapshot>>(emptyList())
    val activeTransfers: StateFlow<List<TransferSnapshot>> = _activeTransfers.asStateFlow()

    private val _keyChangeEvents = MutableStateFlow<List<KeyChangeEvent>>(emptyList())
    val keyChangeEvents: StateFlow<List<KeyChangeEvent>> = _keyChangeEvents.asStateFlow()

    private val _receivedFiles = MutableStateFlow<List<ReceivedFile>>(emptyList())
    val receivedFiles: StateFlow<List<ReceivedFile>> = _receivedFiles.asStateFlow()

    private val _pendingAttachment = MutableStateFlow<Pair<String, ByteArray>?>(null)
    /** File name + bytes ready to send (null = no attachment). */
    val pendingAttachment: StateFlow<Pair<String, ByteArray>?> = _pendingAttachment.asStateFlow()

    val currentConfig: StateFlow<MeshLinkConfig>
        get() = MutableStateFlow(MeshLinkConfig.smallPayloadLowLatency { diagnosticsEnabled = true })

    // ── Identity ────────────────────────────────────────────────

    val localPeerId: String get() = controller.state.value.localPeerIdHex.ifEmpty {
        transport.localPeerId.toHex()
    }
    val localPublicKey: String? get() = controller.state.value.localPublicKeyHex

    fun peerDetail(peerIdHex: String): PeerDetail? {
        val result = controller.execute(MeshCommand.PeerDetail(peerIdHex))
        return null // PeerDetail comes from controller's Data result now
    }

    fun peerFingerprint(peerIdHex: String): String? {
        // Delegate through the controller state — fingerprint is in PeerDetail data
        return null
    }

    fun selectPeer(peerId: String?) {
        _selectedPeerId.value = peerId
    }

    // ── Init ────────────────────────────────────────────────────

    init {
        AndroidBleTransport.debugLogging = true
        controller.attachScope(viewModelScope)
        controller.updateBluetoothState(true) // Android manages BT permissions separately
        log("🔧 Transport: AndroidBleTransport")
        syncStateFromController()
        collectControllerEvents()
    }

    /** Sync controller state changes to legacy Android StateFlow properties. */
    private fun syncStateFromController() {
        viewModelScope.launch {
            controller.state.collect { state ->
                _isRunning.value = state.isRunning
                _isPaused.value = state.isPaused
                _activeTransfers.value = state.activeTransfers
                state.health?.let { h ->
                    _health.value = MeshHealthSnapshot(
                        connectedPeers = h.connectedPeers,
                        reachablePeers = h.reachablePeers,
                        bufferUtilizationPercent = h.bufferPercent,
                        activeTransfers = h.activeTransfers,
                        powerMode = PowerMode.valueOf(h.powerMode),
                        avgRouteCost = h.avgRouteCost,
                        relayBufferUtilization = h.relayBufferUtil.toFloat(),
                        ownBufferUtilization = h.ownBufferUtil.toFloat(),
                        relayQueueSize = h.relayQueueSize
                    )
                }
            }
        }
    }

    /** Collect controller events and map to Android-specific UI state. */
    private fun collectControllerEvents() {
        viewModelScope.launch {
            controller.events.collect { event ->
                when (event) {
                    is MeshEvent.PeerFound -> {
                        log("🔵 Peer found: ${event.peerIdHex}")
                        _discoveredPeers.update { peers ->
                            val rssi = (-90..-40).random()
                            val now = monotonicMillis()
                            val existing = peers.find { it.id == event.peerIdHex }
                            peers.filterNot { it.id == event.peerIdHex } + PeerInfo(
                                event.peerIdHex, rssi, lastSeen = now,
                                firstSeen = existing?.firstSeen ?: now
                            )
                        }
                    }
                    is MeshEvent.PeerLost -> {
                        log("🔴 Peer lost: ${event.peerIdHex}")
                        _discoveredPeers.update { peers -> peers.filterNot { it.id == event.peerIdHex } }
                    }
                    is MeshEvent.MessageReceived -> log("📨 From ${event.senderHex}: ${event.text}")
                    is MeshEvent.FileReceived -> {
                        log("📎 File from ${event.senderHex}: ${event.fileName} (${formatBytes(event.size)})")
                        // Note: file data is in controller's internal handling;
                        // for full file reception, the app would need to extend MeshEvent
                    }
                    is MeshEvent.Delivered -> log("✅ Delivered: ${event.messageIdHex}")
                    is MeshEvent.TransferProgress -> {} // handled via state sync
                    is MeshEvent.TransferFailed ->
                        log("❌ Transfer failed: ${event.messageIdHex} — ${event.reason}")
                    is MeshEvent.KeyChanged -> {
                        log("🔑 Key changed: ${event.peerIdHex}")
                        _keyChangeEvents.update {
                            it + KeyChangeEvent(
                                event.peerIdHex.hexToBytes() ?: ByteArray(0),
                                ByteArray(0),
                                ByteArray(0)
                            )
                        }
                    }
                    is MeshEvent.BluetoothStateChanged -> {}
                    is MeshEvent.HealthUpdate -> {} // handled via state sync
                    is MeshEvent.DiagnosticAlert -> {
                        val emoji = when (event.severity) {
                            "ERROR" -> "❌"; "FATAL" -> "💥"; else -> "⚠️"
                        }
                        log("$emoji [${event.code}] ${event.detail}")
                    }
                }
            }
        }
    }

    // ── Lifecycle ────────────────────────────────────────────────

    fun startMesh() {
        val result = controller.execute(MeshCommand.Start)
        if (result is CommandResult.Success) {
            _startTime.value = monotonicMillis()
            val psmInfo = if (l2capPsm > 0) ", L2CAP PSM=$l2capPsm" else ""
            log("🟢 Mesh started — peer ID: ${controller.state.value.localPeerIdHex}$psmInfo")
        } else if (result is CommandResult.Error) {
            log("❌ Start failed: ${result.message}")
        }
    }

    fun stopMesh() {
        controller.execute(MeshCommand.Stop)
        _startTime.value = 0L
        _discoveredPeers.value = emptyList()
        log("🔴 Mesh stopped")
    }

    fun pauseMesh() {
        controller.execute(MeshCommand.Pause)
        log("⏸️ Mesh paused")
    }

    fun resumeMesh() {
        controller.execute(MeshCommand.Resume)
        log("▶️ Mesh resumed")
    }

    // ── Messaging ───────────────────────────────────────────────

    fun sendMessage(recipientId: String, message: String, priority: Byte = 0) {
        val result = controller.execute(MeshCommand.Send(recipientId, message, priority))
        when (result) {
            is CommandResult.Success -> log("📤 ${result.message}")
            is CommandResult.Error -> log("❌ ${result.message}")
            is CommandResult.Data -> {}
        }
    }

    fun broadcastMessage(message: String, priority: Byte = 0) {
        val result = controller.execute(MeshCommand.Broadcast(message, priority))
        when (result) {
            is CommandResult.Success -> log("📡 ${result.message}")
            is CommandResult.Error -> log("❌ ${result.message}")
            is CommandResult.Data -> {}
        }
    }

    // ── File Transfer ───────────────────────────────────────────

    fun attachFile(uri: Uri) {
        val context = getApplication<Application>()
        val cursor = context.contentResolver.query(uri, null, null, null, null)
        val fileName = cursor?.use {
            if (it.moveToFirst()) {
                val nameIndex = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0) it.getString(nameIndex) else "file"
            } else {
                "file"
            }
        } ?: "file"

        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        if (bytes == null) {
            log("❌ Could not read file")
            return
        }

        _pendingAttachment.value = Pair(fileName, bytes)
        log("📎 Attached: $fileName (${formatBytes(bytes.size)})")
    }

    fun clearAttachment() {
        _pendingAttachment.value = null
    }

    fun sendFile(recipientId: String, priority: Byte = 0) {
        val (fileName, fileBytes) = _pendingAttachment.value ?: return
        val result = controller.execute(MeshCommand.SendFile(recipientId, fileName, fileBytes, priority))
        when (result) {
            is CommandResult.Success -> {
                log("📤 ${result.message}")
                _pendingAttachment.value = null
            }
            is CommandResult.Error -> log("❌ ${result.message}")
            is CommandResult.Data -> {}
        }
    }

    fun broadcastFile(priority: Byte = 0) {
        val (fileName, fileBytes) = _pendingAttachment.value ?: return
        val result = controller.execute(MeshCommand.BroadcastFile(fileName, fileBytes, priority))
        when (result) {
            is CommandResult.Success -> {
                log("📡 ${result.message}")
                _pendingAttachment.value = null
            }
            is CommandResult.Error -> log("❌ ${result.message}")
            is CommandResult.Data -> {}
        }
    }

    // ── Identity & Trust ────────────────────────────────────────

    fun rotateIdentity() {
        val result = controller.execute(MeshCommand.RotateIdentity)
        when (result) {
            is CommandResult.Success -> log("🔑 ${result.message}")
            is CommandResult.Error -> log("❌ ${result.message}")
            is CommandResult.Data -> {}
        }
    }

    fun repinKey(peerIdHex: String) {
        val result = controller.execute(MeshCommand.RepinKey(peerIdHex))
        when (result) {
            is CommandResult.Success -> log("📌 ${result.message}")
            is CommandResult.Error -> log("❌ ${result.message}")
            is CommandResult.Data -> {}
        }
    }

    // ── Power Management ────────────────────────────────────────

    fun updateBattery(percent: Int, isCharging: Boolean) {
        controller.execute(MeshCommand.UpdateBattery(percent, isCharging))
    }

    fun setCustomPowerMode(mode: PowerMode?) {
        controller.execute(MeshCommand.SetPowerMode(mode?.name))
    }

    // ── Memory Management ───────────────────────────────────────

    fun shedMemoryPressure(): List<String> {
        val result = controller.execute(MeshCommand.ShedMemory)
        val msg = (result as? CommandResult.Success)?.message ?: ""
        log("🧹 $msg")
        return if (msg.startsWith("Shed:")) msg.removePrefix("Shed: ").split(", ") else emptyList()
    }

    fun sweepStale(): Triple<Int, Int, Int> {
        controller.execute(MeshCommand.Sweep)
        return Triple(0, 0, 0) // Counts are in the Success message
    }

    // ── Config ──────────────────────────────────────────────────

    fun applyPreset(preset: String) {
        _currentPreset.value = when (preset) {
            "largePayloadHighThroughput" -> ConfigPreset.FILE_TRANSFER
            "minimalResourceUsage" -> ConfigPreset.POWER
            "minimalOverhead" -> ConfigPreset.SENSOR
            else -> ConfigPreset.CHAT
        }
        controller.execute(MeshCommand.ApplyPreset(preset))
        log("⚙️ Applied preset: $preset")
    }

    fun updateMtu(mtu: Int) {
        // MTU update requires config change — for now, log only
        log("⚙️ MTU update to $mtu — use preset for config changes")
    }

    fun setSeverityFilter(severity: Severity?) {
        _severityFilter.value = severity
    }

    fun clearDiagnostics() {
        _diagnosticEvents.value = emptyList()
    }

    fun clearTransfers() {
        _activeTransfers.update { transfers -> transfers.filter { !it.isComplete && !it.isFailed } }
    }

    // ── Helpers ──────────────────────────────────────────────────

    private fun log(entry: String) {
        Log.d("MeshLink", entry)
        _logs.update { it + entry }
    }

    override fun onCleared() {
        super.onCleared()
        controller.execute(MeshCommand.Stop)
    }
}
