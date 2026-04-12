package io.meshlink.sample

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.meshlink.MeshLink
import io.meshlink.config.MeshLinkConfig
import io.meshlink.crypto.CryptoProvider
import io.meshlink.diagnostics.DiagnosticEvent
import io.meshlink.diagnostics.MeshHealthSnapshot
import io.meshlink.diagnostics.Severity
import io.meshlink.model.KeyChangeEvent
import io.meshlink.model.PeerDetail
import io.meshlink.model.PeerEvent
import io.meshlink.model.TransferProgress
import io.meshlink.power.PowerMode
import io.meshlink.transport.AndroidBleTransport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Lightweight descriptor of a discovered peer for the mesh visualizer. */
data class PeerInfo(
    val id: String,
    val rssi: Int,
    val lastSeen: Long,
    val firstSeen: Long,
)

/** Tracks an in-flight file or message transfer. */
data class TransferState(
    val messageIdHex: String,
    val label: String,
    val fraction: Float,
    val isComplete: Boolean = false,
    val isFailed: Boolean = false,
    val failureReason: String? = null,
)

/** Represents a received file attachment. */
data class ReceivedFile(
    val senderHex: String,
    val fileName: String,
    val data: ByteArray,
    val receivedAt: Long = System.currentTimeMillis(),
)

class MeshLinkViewModel(application: Application) : AndroidViewModel(application) {

    private val transport = AndroidBleTransport(application)

    private var _currentConfig = MutableStateFlow(MeshLinkConfig.smallPayloadLowLatency { diagnosticsEnabled = true })
    val currentConfig: StateFlow<MeshLinkConfig> = _currentConfig.asStateFlow()

    private val _currentPreset = MutableStateFlow(ConfigPreset.CHAT)
    val currentPreset: StateFlow<ConfigPreset> = _currentPreset.asStateFlow()

    private val crypto = CryptoProvider()

    private var meshLink = MeshLink(transport, _currentConfig.value, crypto = crypto)

    // ── UI State ────────────────────────────────────────────────

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    private val _health = MutableStateFlow(meshLink.meshHealth())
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

    private val _activeTransfers = MutableStateFlow<List<TransferState>>(emptyList())
    val activeTransfers: StateFlow<List<TransferState>> = _activeTransfers.asStateFlow()

    private val _keyChangeEvents = MutableStateFlow<List<KeyChangeEvent>>(emptyList())
    val keyChangeEvents: StateFlow<List<KeyChangeEvent>> = _keyChangeEvents.asStateFlow()

    private val _receivedFiles = MutableStateFlow<List<ReceivedFile>>(emptyList())
    val receivedFiles: StateFlow<List<ReceivedFile>> = _receivedFiles.asStateFlow()

    private val _pendingAttachment = MutableStateFlow<Pair<String, ByteArray>?>(null)
    /** File name + bytes ready to send (null = no attachment). */
    val pendingAttachment: StateFlow<Pair<String, ByteArray>?> = _pendingAttachment.asStateFlow()

    // ── Identity ────────────────────────────────────────────────

    val localPeerId: String get() = transport.localPeerId.toHex()
    val localPublicKey: String? get() = meshLink.localPublicKey?.toHex()

    fun peerDetail(peerIdHex: String): PeerDetail? = meshLink.peerDetail(peerIdHex)
    fun peerFingerprint(peerIdHex: String): String? = meshLink.peerFingerprint(peerIdHex)

    fun selectPeer(peerId: String?) {
        _selectedPeerId.value = peerId
    }

    // ── Init ────────────────────────────────────────────────────

    init {
        AndroidBleTransport.debugLogging = true
        log("🔧 Transport: AndroidBleTransport (peer: ${transport.localPeerId.toHex()})")
        collectFlows()
    }

    private fun collectFlows() {
        viewModelScope.launch {
            meshLink.messages.collect { message ->
                val senderHex = message.senderId.toHex()
                val payload = message.payload
                val parsed = parseFileEnvelope(payload)
                if (parsed != null) {
                    log("📎 File from $senderHex: ${parsed.first} (${formatBytes(parsed.second.size)})")
                    _receivedFiles.update { it + ReceivedFile(senderHex, parsed.first, parsed.second) }
                } else {
                    log("📨 Message from $senderHex: ${payload.decodeToString()}")
                }
            }
        }
        viewModelScope.launch {
            meshLink.peers.collect { event ->
                when (event) {
                    is PeerEvent.Found -> {
                        val hexId = event.peerId.toHex()
                        log("🔵 Peer found: $hexId")
                        _discoveredPeers.update { peers ->
                            val rssi = (-90..-40).random()
                            val now = System.currentTimeMillis()
                            val existing = peers.find { it.id == hexId }
                            peers.filterNot { it.id == hexId } + PeerInfo(
                                hexId, rssi, lastSeen = now, firstSeen = existing?.firstSeen ?: now,
                            )
                        }
                    }
                    is PeerEvent.Lost -> {
                        val hexId = event.peerId.toHex()
                        log("🔴 Peer lost: $hexId")
                        _discoveredPeers.update { peers -> peers.filterNot { it.id == hexId } }
                    }
                }
            }
        }
        viewModelScope.launch {
            meshLink.meshHealthFlow.collect { snapshot -> _health.value = snapshot }
        }
        viewModelScope.launch {
            meshLink.deliveryConfirmations.collect { msgId ->
                log("✅ Delivered: $msgId")
                _activeTransfers.update { transfers ->
                    transfers.map {
                        if (it.messageIdHex == msgId.hex) it.copy(isComplete = true, fraction = 1f) else it
                    }
                }
            }
        }
        viewModelScope.launch {
            meshLink.transferProgress.collect { progress ->
                _activeTransfers.update { transfers ->
                    val existing = transfers.find { it.messageIdHex == progress.messageId.hex }
                    if (existing != null) {
                        transfers.map {
                            if (it.messageIdHex == progress.messageId.hex) {
                                it.copy(fraction = progress.fraction)
                            } else {
                                it
                            }
                        }
                    } else {
                        transfers + TransferState(
                            progress.messageId.hex,
                            "Transfer",
                            progress.fraction,
                        )
                    }
                }
            }
        }
        viewModelScope.launch {
            meshLink.transferFailures.collect { failure ->
                log("❌ Transfer failed: ${failure.messageId} — ${failure.reason}")
                _activeTransfers.update { transfers ->
                    transfers.map {
                        if (it.messageIdHex == failure.messageId.hex) {
                            it.copy(isFailed = true, failureReason = failure.reason.name)
                        } else {
                            it
                        }
                    }
                }
            }
        }
        viewModelScope.launch {
            meshLink.keyChanges.collect { event ->
                val peerHex = event.peerId.toHex()
                log("🔑 Key changed: $peerHex")
                _keyChangeEvents.update { it + event }
            }
        }
        viewModelScope.launch {
            meshLink.diagnosticEvents.collect { event ->
                val emoji = when (event.severity) {
                    Severity.INFO -> "ℹ️"; Severity.WARN -> "⚠️"
                    Severity.ERROR -> "❌"; Severity.FATAL -> "💥"
                }
                val detail = event.payload["message"] ?: ""
                log("$emoji [${event.code}] $detail")
                _diagnosticEvents.update { (it + event).takeLast(500) }
            }
        }
    }

    // ── Lifecycle ────────────────────────────────────────────────

    fun startMesh() {
        meshLink.start()
            .onSuccess {
                _isRunning.value = true
                _isPaused.value = false
                _startTime.value = System.currentTimeMillis()
                log("🟢 Mesh started")
            }
            .onFailure { log("❌ Start failed: ${it.message}") }
    }

    fun stopMesh() {
        meshLink.stop()
        _isRunning.value = false
        _isPaused.value = false
        _startTime.value = 0L
        _discoveredPeers.value = emptyList()
        _activeTransfers.value = emptyList()
        _health.value = meshLink.meshHealth()
        log("🔴 Mesh stopped")
    }

    fun pauseMesh() {
        meshLink.pause()
        _isPaused.value = true
        log("⏸️ Mesh paused")
    }

    fun resumeMesh() {
        meshLink.resume()
        _isPaused.value = false
        log("▶️ Mesh resumed")
    }

    // ── Messaging ───────────────────────────────────────────────

    fun sendMessage(recipientId: String, message: String, priority: Byte = 0) {
        val recipientBytes = recipientId.hexToByteArray()
        meshLink.send(recipientBytes, message.encodeToByteArray(), priority)
            .onSuccess { result ->
                log("📤 Sent (${result.messageId}) to ${recipientId.take(12)}…")
                _activeTransfers.update {
                    it + TransferState(result.messageId.hex, "Text: ${message.take(20)}", 0f)
                }
            }
            .onFailure { log("❌ Send failed: ${it.message}") }
    }

    fun broadcastMessage(message: String, priority: Byte = 0) {
        meshLink.broadcast(message.encodeToByteArray(), maxHops = _currentConfig.value.broadcastTtl, priority)
            .onSuccess { log("📡 Broadcast ($it): $message") }
            .onFailure { log("❌ Broadcast failed: ${it.message}") }
    }

    // ── File Transfer ───────────────────────────────────────────

    /** Read a file from a content URI and stage it as a pending attachment. */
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

        val maxSize = _currentConfig.value.maxMessageSize
        if (bytes.size > maxSize) {
            log("⚠️ File too large (${formatBytes(bytes.size)}) — max ${formatBytes(maxSize)}. Switch to File Transfer preset.")
            return
        }

        _pendingAttachment.value = Pair(fileName, bytes)
        log("📎 Attached: $fileName (${formatBytes(bytes.size)})")
    }

    fun clearAttachment() {
        _pendingAttachment.value = null
    }

    /** Send the pending attachment to a peer, wrapped in a file envelope. */
    fun sendFile(recipientId: String, priority: Byte = 0) {
        val (fileName, fileBytes) = _pendingAttachment.value ?: return
        val envelope = buildFileEnvelope(fileName, fileBytes)
        val recipientBytes = recipientId.hexToByteArray()
        meshLink.send(recipientBytes, envelope, priority)
            .onSuccess { result ->
                log("📤 Sending file '$fileName' (${formatBytes(fileBytes.size)}) to ${recipientId.take(12)}…")
                _activeTransfers.update {
                    it + TransferState(result.messageId.hex, "File: $fileName", 0f)
                }
                _pendingAttachment.value = null
            }
            .onFailure { log("❌ File send failed: ${it.message}") }
    }

    fun broadcastFile(priority: Byte = 0) {
        val (fileName, fileBytes) = _pendingAttachment.value ?: return
        val envelope = buildFileEnvelope(fileName, fileBytes)
        meshLink.broadcast(envelope, maxHops = _currentConfig.value.broadcastTtl, priority)
            .onSuccess {
                log("📡 Broadcast file '$fileName' ($it)")
                _pendingAttachment.value = null
            }
            .onFailure { log("❌ File broadcast failed: ${it.message}") }
    }

    // ── Identity & Trust ────────────────────────────────────────

    fun rotateIdentity() {
        meshLink.rotateIdentity()
            .onSuccess { log("🔑 Identity rotated. New key: ${meshLink.localPublicKey?.toHex()?.take(16)}…") }
            .onFailure { log("❌ Rotate failed: ${it.message}") }
    }

    fun repinKey(peerIdHex: String) {
        meshLink.repinKey(peerIdHex)
            .onSuccess { log("📌 Re-pinned key for $peerIdHex") }
            .onFailure { log("❌ Re-pin failed: ${it.message}") }
    }

    // ── Power Management ────────────────────────────────────────

    fun updateBattery(percent: Int, isCharging: Boolean) {
        meshLink.updateBattery(percent, isCharging)
        _health.value = meshLink.meshHealth()
        log("🔋 Battery: $percent%${if (isCharging) " ⚡" else ""}")
    }

    fun setCustomPowerMode(mode: PowerMode?) {
        meshLink.setCustomPowerMode(mode)
        _health.value = meshLink.meshHealth()
        log("⚡ Power mode: ${mode?.name ?: "Auto"}")
    }

    // ── Memory Management ───────────────────────────────────────

    fun shedMemoryPressure(): List<String> {
        val actions = meshLink.shedMemoryPressure()
        if (actions.isNotEmpty()) log("🧹 Shed: ${actions.joinToString()}")
        else log("🧹 No memory pressure to shed")
        return actions
    }

    fun sweepStale(): Triple<Int, Int, Int> {
        val transfers = meshLink.sweepStaleTransfers(30_000L)
        val reassemblies = meshLink.sweepStaleReassemblies(30_000L)
        val pending = meshLink.sweepExpiredPendingMessages()
        log("🧹 Sweep: $transfers transfers, $reassemblies reassemblies, $pending pending")
        return Triple(transfers, reassemblies, pending)
    }

    // ── Config ──────────────────────────────────────────────────

    fun applyPreset(preset: String) {
        val wasRunning = _isRunning.value
        if (wasRunning) meshLink.stop()

        val newConfig = when (preset) {
            "largePayloadHighThroughput" -> {
                _currentPreset.value = ConfigPreset.FILE_TRANSFER
                MeshLinkConfig.largePayloadHighThroughput { diagnosticsEnabled = true }
            }
            "minimalResourceUsage" -> {
                _currentPreset.value = ConfigPreset.POWER
                MeshLinkConfig.minimalResourceUsage { diagnosticsEnabled = true }
            }
            "minimalOverhead" -> {
                _currentPreset.value = ConfigPreset.SENSOR
                MeshLinkConfig.minimalOverhead { diagnosticsEnabled = true }
            }
            else -> {
                _currentPreset.value = ConfigPreset.CHAT
                MeshLinkConfig.smallPayloadLowLatency { diagnosticsEnabled = true }
            }
        }
        _currentConfig.value = newConfig
        meshLink = MeshLink(transport, newConfig, crypto = crypto)
        collectFlows()
        log("⚙️ Applied preset: $preset")
        if (wasRunning) startMesh()
    }

    fun updateMtu(mtu: Int) {
        val wasRunning = _isRunning.value
        if (wasRunning) meshLink.stop()
        val newConfig = _currentConfig.value.copy(mtu = mtu)
        _currentConfig.value = newConfig
        meshLink = MeshLink(transport, newConfig, crypto = crypto)
        collectFlows()
        if (wasRunning) startMesh()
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
        meshLink.stop()
    }

    companion object {
        /**
         * File envelope format:
         * [4B name_length LE][name UTF-8][file bytes]
         *
         * This is a sample-app convention, not a library protocol.
         */
        private const val FILE_ENVELOPE_MAGIC = 0x464C // "FL"

        fun buildFileEnvelope(fileName: String, fileBytes: ByteArray): ByteArray {
            val nameBytes = fileName.encodeToByteArray()
            val envelope = ByteArray(4 + nameBytes.size + fileBytes.size)
            // Magic + name length (2B LE each)
            envelope[0] = (FILE_ENVELOPE_MAGIC and 0xFF).toByte()
            envelope[1] = (FILE_ENVELOPE_MAGIC shr 8).toByte()
            envelope[2] = (nameBytes.size and 0xFF).toByte()
            envelope[3] = (nameBytes.size shr 8).toByte()
            nameBytes.copyInto(envelope, 4)
            fileBytes.copyInto(envelope, 4 + nameBytes.size)
            return envelope
        }

        fun parseFileEnvelope(payload: ByteArray): Pair<String, ByteArray>? {
            if (payload.size < 4) return null
            val magic = (payload[0].toInt() and 0xFF) or ((payload[1].toInt() and 0xFF) shl 8)
            if (magic != FILE_ENVELOPE_MAGIC) return null
            val nameLen = (payload[2].toInt() and 0xFF) or ((payload[3].toInt() and 0xFF) shl 8)
            if (payload.size < 4 + nameLen) return null
            val fileName = payload.copyOfRange(4, 4 + nameLen).decodeToString()
            val fileBytes = payload.copyOfRange(4 + nameLen, payload.size)
            return Pair(fileName, fileBytes)
        }
    }
}

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

private fun String.hexToByteArray(): ByteArray {
    check(length % 2 == 0) { "Hex string must have even length" }
    return chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}

fun formatBytes(bytes: Int): String = when {
    bytes >= 1_048_576 -> "${"%.1f".format(bytes / 1_048_576.0)} MB"
    bytes >= 1_024 -> "${"%.1f".format(bytes / 1_024.0)} KB"
    else -> "$bytes B"
}
