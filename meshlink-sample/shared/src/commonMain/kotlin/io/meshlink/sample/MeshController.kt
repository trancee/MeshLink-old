package io.meshlink.sample

import io.meshlink.MeshLink
import io.meshlink.config.MeshLinkConfig
import io.meshlink.crypto.CryptoProvider
import io.meshlink.diagnostics.DiagnosticCode
import io.meshlink.diagnostics.DiagnosticEvent
import io.meshlink.diagnostics.Severity
import io.meshlink.model.PeerEvent
import io.meshlink.model.SendResult
import io.meshlink.power.PowerMode
import io.meshlink.transport.BleTransport
import io.meshlink.transport.L2capChannel
import io.meshlink.util.PlatformLock
import io.meshlink.util.monotonicMillis
import io.meshlink.util.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Platform-agnostic mesh state manager with 3 entry points:
 * - [state] — observable immutable snapshot of all app state
 * - [execute] — synchronous command dispatch
 * - [events] — async event stream for UI reactions
 *
 * Owns all MeshLink flow collection, state mutation, event log,
 * and config lifecycle. Does NOT touch any I/O (no println, no readln).
 */
class MeshController(
    private val transportFactory: () -> BleTransport,
    private val initialConfig: MeshLinkConfig,
    private val crypto: CryptoProvider,
    private val l2capChannelFactory: (suspend (peerId: ByteArray, psm: Int) -> L2capChannel?)? = null,
    private val localL2capPsm: () -> Int = { 0 },
    private val clock: () -> Long = { monotonicMillis() },
    private val maxLogLines: Int = 200
) {
    private val _state = MutableStateFlow(MeshState())
    /** Single source of truth — immutable snapshot of all app state. */
    val state: StateFlow<MeshState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<MeshEvent>(extraBufferCapacity = 64)
    /** Async events from the mesh for UI rendering. */
    val events: SharedFlow<MeshEvent> = _events.asSharedFlow()

    /** Buffered diagnostic events collected from the diagnosticEvents flow. */
    private val _diagnosticBuffer = ArrayDeque<DiagnosticEvent>()
    private val diagnosticBufferLock = PlatformLock()

    private var transport: BleTransport = transportFactory()
    private var mesh: MeshLink = MeshLink(
        transport, initialConfig, crypto = crypto,
        l2capChannelFactory = l2capChannelFactory, localL2capPsm = localL2capPsm
    )
    private var currentConfig: MeshLinkConfig = initialConfig
    private var collectorJob: Job? = null
    private var scope: CoroutineScope? = null

    /**
     * Attach a coroutine scope for flow collection. Must be called before
     * [execute] with [MeshCommand.Start]. The scope should live as long
     * as the app (e.g. `runBlocking` scope or `viewModelScope`).
     */
    fun attachScope(scope: CoroutineScope) {
        this.scope = scope
    }

    /** Execute a command synchronously. Returns transient feedback. */
    fun execute(command: MeshCommand): CommandResult = when (command) {
        is MeshCommand.Start -> cmdStart()
        is MeshCommand.Stop -> cmdStop()
        is MeshCommand.Pause -> cmdPause()
        is MeshCommand.Resume -> cmdResume()
        is MeshCommand.Send -> cmdSend(command)
        is MeshCommand.Broadcast -> cmdBroadcast(command)
        is MeshCommand.SendFile -> cmdSendFile(command)
        is MeshCommand.BroadcastFile -> cmdBroadcastFile(command)
        is MeshCommand.ListPeers -> cmdListPeers()
        is MeshCommand.PeerDetail -> cmdPeerDetail(command)
        is MeshCommand.Health -> cmdHealth()
        is MeshCommand.Diagnostics -> cmdDiagnostics()
        is MeshCommand.ShowLog -> cmdShowLog(command)
        is MeshCommand.Config -> cmdConfig()
        is MeshCommand.RotateIdentity -> cmdRotateIdentity()
        is MeshCommand.RepinKey -> cmdRepinKey(command)
        is MeshCommand.Sweep -> cmdSweep()
        is MeshCommand.ShedMemory -> cmdShedMemory()
        is MeshCommand.ApplyPreset -> cmdApplyPreset(command)
        is MeshCommand.UpdateBattery -> cmdUpdateBattery(command)
        is MeshCommand.SetPowerMode -> cmdSetPowerMode(command)
    }

    // ── Lifecycle commands ───────────────────────────────────────

    private fun cmdStart(): CommandResult {
        if (_state.value.isRunning) return CommandResult.Error("Mesh is already running")
        if (!_state.value.bluetoothAvailable) return CommandResult.Error("Bluetooth is not available")
        val activeScope = scope ?: return CommandResult.Error("No scope attached — call attachScope() first")
        return mesh.start().fold(
            onSuccess = {
                val parentJob = Job(activeScope.coroutineContext[Job])
                val childScope = CoroutineScope(activeScope.coroutineContext + parentJob)
                launchCollectors(childScope)
                collectorJob = parentJob
                _state.update { s ->
                    s.copy(
                        isRunning = true,
                        localPeerIdHex = mesh.localPublicKey?.let {
                            crypto.sha256(it).copyOfRange(0, 12).toHex()
                        } ?: transport.localPeerId.toHex(),
                        localPublicKeyHex = mesh.localPublicKey?.toHex()
                    )
                }
                val psm = localL2capPsm()
                val psmSuffix = if (psm > 0) ", L2CAP PSM=$psm" else ""
                addLog("STARTED", "Mesh active — peer ID: ${_state.value.localPeerIdHex}$psmSuffix")
                CommandResult.Success("Mesh started — peer ID: ${_state.value.localPeerIdHex}$psmSuffix")
            },
            onFailure = {
                addLog("ERROR", "Start failed: ${it.message}")
                CommandResult.Error("Start failed: ${it.message}")
            }
        )
    }

    private fun cmdStop(): CommandResult {
        if (!_state.value.isRunning) return CommandResult.Error("Mesh is not running")
        mesh.stop()
        collectorJob?.cancel()
        collectorJob = null
        _state.update { s ->
            s.copy(isRunning = false, isPaused = false, health = null, peers = emptyList(), activeTransfers = emptyList())
        }
        addLog("STOPPED", "Mesh stopped")
        return CommandResult.Success("Mesh stopped")
    }

    private fun cmdPause(): CommandResult {
        if (!requireRunning()) return CommandResult.Error("Mesh is not running")
        if (_state.value.isPaused) return CommandResult.Error("Already paused")
        mesh.pause()
        _state.update { it.copy(isPaused = true) }
        addLog("PAUSED", "Mesh paused — outgoing messages will be queued")
        return CommandResult.Success("Mesh paused")
    }

    private fun cmdResume(): CommandResult {
        if (!requireRunning()) return CommandResult.Error("Mesh is not running")
        if (!_state.value.isPaused) return CommandResult.Error("Not paused")
        mesh.resume()
        _state.update { it.copy(isPaused = false) }
        addLog("RESUMED", "Mesh resumed")
        return CommandResult.Success("Mesh resumed")
    }

    // ── Messaging commands ───────────────────────────────────────

    private fun cmdSend(cmd: MeshCommand.Send): CommandResult {
        if (!requireRunning()) return CommandResult.Error("Mesh is not running")
        val peerId = cmd.peerIdHex.hexToBytes()
            ?: return CommandResult.Error("Invalid hex peer ID: ${cmd.peerIdHex}")
        val payload = cmd.message.encodeToByteArray()
        return mesh.send(peerId, payload, cmd.priority).fold(
            onSuccess = { result ->
                val idHex = result.messageId.hex.take(8)
                _state.update { s ->
                    s.copy(activeTransfers = s.activeTransfers + TransferSnapshot(result.messageId.hex, "Text: ${cmd.message.take(20)}", 0f))
                }
                when (result) {
                    is SendResult.Sent -> {
                        addLog("SENT", "To ${cmd.peerIdHex.take(8)}…: ${cmd.message} (id: $idHex…)")
                        CommandResult.Success("Sent to ${cmd.peerIdHex.take(8)}… (id: $idHex…)")
                    }
                    is SendResult.Queued -> {
                        addLog("QUEUED", "To ${cmd.peerIdHex.take(8)}…: ${cmd.message} (${result.reason})")
                        CommandResult.Success("Queued for ${cmd.peerIdHex.take(8)}… (${result.reason})")
                    }
                }
            },
            onFailure = {
                addLog("SEND FAIL", it.message ?: "unknown error")
                CommandResult.Error("Send failed: ${it.message}")
            }
        )
    }

    private fun cmdBroadcast(cmd: MeshCommand.Broadcast): CommandResult {
        if (!requireRunning()) return CommandResult.Error("Mesh is not running")
        return mesh.broadcast(cmd.message.encodeToByteArray(), currentConfig.broadcastTtl, cmd.priority).fold(
            onSuccess = { id ->
                addLog("BROADCAST", "${cmd.message} (id: ${id.hex.take(8)}…)")
                CommandResult.Success("Broadcast sent (id: ${id.hex.take(8)}…)")
            },
            onFailure = {
                addLog("BCAST FAIL", it.message ?: "unknown error")
                CommandResult.Error("Broadcast failed: ${it.message}")
            }
        )
    }

    private fun cmdSendFile(cmd: MeshCommand.SendFile): CommandResult {
        if (!requireRunning()) return CommandResult.Error("Mesh is not running")
        val peerId = cmd.peerIdHex.hexToBytes()
            ?: return CommandResult.Error("Invalid hex peer ID: ${cmd.peerIdHex}")
        if (cmd.data.size > currentConfig.maxMessageSize) {
            return CommandResult.Error(
                "File too large (${formatBytes(cmd.data.size)}) — max ${formatBytes(currentConfig.maxMessageSize)}"
            )
        }
        val envelope = buildFileEnvelope(cmd.fileName, cmd.data)
        return mesh.send(peerId, envelope, cmd.priority).fold(
            onSuccess = { result ->
                _state.update { s ->
                    s.copy(activeTransfers = s.activeTransfers + TransferSnapshot(
                        result.messageId.hex, "File: ${cmd.fileName}", 0f
                    ))
                }
                addLog("SENT FILE", "'${cmd.fileName}' (${formatBytes(cmd.data.size)}) to ${cmd.peerIdHex.take(8)}…")
                CommandResult.Success("Sending file '${cmd.fileName}' to ${cmd.peerIdHex.take(8)}…")
            },
            onFailure = {
                addLog("FILE SEND FAIL", it.message ?: "unknown error")
                CommandResult.Error("File send failed: ${it.message}")
            }
        )
    }

    private fun cmdBroadcastFile(cmd: MeshCommand.BroadcastFile): CommandResult {
        if (!requireRunning()) return CommandResult.Error("Mesh is not running")
        if (cmd.data.size > currentConfig.maxMessageSize) {
            return CommandResult.Error(
                "File too large (${formatBytes(cmd.data.size)}) — max ${formatBytes(currentConfig.maxMessageSize)}"
            )
        }
        val envelope = buildFileEnvelope(cmd.fileName, cmd.data)
        return mesh.broadcast(envelope, currentConfig.broadcastTtl, cmd.priority).fold(
            onSuccess = { id ->
                addLog("BCAST FILE", "'${cmd.fileName}' (id: ${id.hex.take(8)}…)")
                CommandResult.Success("Broadcast file '${cmd.fileName}' sent")
            },
            onFailure = {
                addLog("FILE BCAST FAIL", it.message ?: "unknown error")
                CommandResult.Error("File broadcast failed: ${it.message}")
            }
        )
    }

    // ── Query commands ───────────────────────────────────────────

    private fun cmdListPeers(): CommandResult {
        if (!requireRunning()) return CommandResult.Error("Mesh is not running")
        val peers = _state.value.peers
        if (peers.isEmpty()) return CommandResult.Data("Peers", listOf("No peers discovered yet."))
        val lines = mutableListOf<String>()
        lines.add("Peer ID       State         Direct  Route         Cost      Failures")
        for (peer in peers) {
            val direct = if (peer.isDirect) "yes" else "no"
            val route = peer.routeNextHop?.take(8)?.let { "$it…" } ?: "—"
            val cost = peer.routeCost?.let { "%.2f".formatDouble(it) } ?: "—"
            lines.add("${peer.idHex.take(8)}…  ${peer.presenceState.padEnd(12)}  $direct    $route  $cost  ${peer.failureCount}")
        }
        return CommandResult.Data("Peers", lines)
    }

    private fun cmdPeerDetail(cmd: MeshCommand.PeerDetail): CommandResult {
        if (!requireRunning()) return CommandResult.Error("Mesh is not running")
        val match = mesh.allPeerDetails().find { it.peerIdHex.startsWith(cmd.idPrefix, ignoreCase = true) }
            ?: return CommandResult.Error("No peer matching '${cmd.idPrefix}'")
        val fp = mesh.peerFingerprint(match.peerIdHex)
        val lines = listOf(
            "Peer ID:        ${match.peerIdHex}",
            "State:          ${match.presenceState.name}",
            "Direct:         ${match.isDirectNeighbor}",
            "Route Next Hop: ${match.routeNextHop ?: "none"}",
            "Route Cost:     ${match.routeCost?.let { "%.4f".formatDouble(it) } ?: "—"}",
            "Route Seq#:     ${match.routeSequenceNumber ?: "—"}",
            "Public Key:     ${match.publicKeyHex?.take(16)?.let { "$it…" } ?: "unknown"}",
            "Failure Rate:   ${"%.1f".formatDouble(match.nextHopFailureRate * 100.0)}%",
            "Failure Count:  ${match.nextHopFailureCount}",
            "Fingerprint:    ${fp ?: "—"}"
        )
        return CommandResult.Data("Peer Detail", lines)
    }

    private fun cmdHealth(): CommandResult {
        if (!requireRunning()) return CommandResult.Error("Mesh is not running")
        val h = mesh.meshHealth()
        val lines = listOf(
            "Connected Peers: ${h.connectedPeers}",
            "Reachable Peers: ${h.reachablePeers}",
            "Power Mode:      ${h.powerMode.name}",
            "Active Transfers:${h.activeTransfers}",
            "Buffer Util:     ${h.bufferUtilizationPercent}%",
            "Own Buffer:      ${"%.1f".formatDouble(h.ownBufferUtilization.toDouble() * 100.0)}%",
            "Relay Buffer:    ${"%.1f".formatDouble(h.relayBufferUtilization.toDouble() * 100.0)}%",
            "Relay Queue:     ${h.relayQueueSize}",
            "Avg Route Cost:  ${"%.4f".formatDouble(h.avgRouteCost)}"
        )
        return CommandResult.Data("Mesh Health", lines)
    }

    /**
     * Drain and format buffered diagnostics collected from [MeshLink.diagnosticEvents].
     *
     * This command returns all currently buffered events in FIFO order and clears the
     * buffer after the snapshot is taken. A second diagnostics command therefore
     * returns no events unless new diagnostics were collected in the meantime.
     */
    private fun cmdDiagnostics(): CommandResult {
        if (!requireRunning()) return CommandResult.Error("Mesh is not running")
        val events = drainDiagnosticBuffer()
        if (events.isEmpty()) return CommandResult.Data("Diagnostics", listOf("No buffered diagnostic events."))
        val lines = events.map { evt ->
            val code = evt.code.displayName()
            val extra = if (evt.payload.isNotEmpty()) {
                evt.payload.entries.joinToString { "${it.key}=${it.value}" }
            } else {
                ""
            }
            "${evt.severity.name.padEnd(5)} $code $extra"
        }
        return CommandResult.Data("Diagnostics (${events.size} events)", lines)
    }

    private fun cmdShowLog(cmd: MeshCommand.ShowLog): CommandResult {
        val lines = _state.value.eventLog.takeLast(cmd.count).map { entry ->
            "${formatTimestamp(entry.timestampMs)}  ${entry.tag}  ${entry.message}"
        }
        if (lines.isEmpty()) return CommandResult.Data("Event Log", listOf("Event log is empty."))
        return CommandResult.Data("Event Log (last ${cmd.count})", lines)
    }

    private fun cmdConfig(): CommandResult {
        val c = currentConfig
        val violations = c.validate()
        val lines = listOf(
            "Max Message Size: ${c.maxMessageSize} bytes",
            "Buffer Capacity:  ${c.bufferCapacity}",
            "MTU:              ${c.mtu}",
            "Max Hops:         ${c.maxHops}",
            "Broadcast TTL:    ${c.broadcastTtl}",
            "Diagnostics:      ${if (c.diagnosticsEnabled) "on" else "off"}",
            "Validation:       ${if (violations.isEmpty()) "OK" else "${violations.size} violations"}"
        )
        return CommandResult.Data("Active Configuration", lines)
    }

    // ── Identity & trust commands ────────────────────────────────

    private fun cmdRotateIdentity(): CommandResult {
        if (!requireRunning()) return CommandResult.Error("Mesh is not running")
        return mesh.rotateIdentity().fold(
            onSuccess = {
                _state.update { s -> s.copy(localPublicKeyHex = mesh.localPublicKey?.toHex()) }
                addLog("IDENTITY", "Key rotated successfully")
                CommandResult.Success("Identity rotated")
            },
            onFailure = {
                addLog("ROTATE FAIL", it.message ?: "unknown error")
                CommandResult.Error("Rotate failed: ${it.message}")
            }
        )
    }

    private fun cmdRepinKey(cmd: MeshCommand.RepinKey): CommandResult {
        if (!requireRunning()) return CommandResult.Error("Mesh is not running")
        return mesh.repinKey(cmd.peerIdHex).fold(
            onSuccess = {
                addLog("RE-PIN", "Re-pinned key for ${cmd.peerIdHex}")
                CommandResult.Success("Re-pinned key for ${cmd.peerIdHex}")
            },
            onFailure = {
                addLog("RE-PIN FAIL", it.message ?: "unknown error")
                CommandResult.Error("Re-pin failed: ${it.message}")
            }
        )
    }

    // ── Maintenance commands ─────────────────────────────────────

    private fun cmdSweep(): CommandResult {
        if (!requireRunning()) return CommandResult.Error("Mesh is not running")
        val t = mesh.sweepStaleTransfers(30_000L)
        val r = mesh.sweepStaleReassemblies(30_000L)
        val p = mesh.sweepExpiredPendingMessages()
        addLog("SWEEP", "transfers=$t reassemblies=$r pending=$p")
        return CommandResult.Success("Sweep: transfers=$t reassemblies=$r pending=$p")
    }

    private fun cmdShedMemory(): CommandResult {
        if (!requireRunning()) return CommandResult.Error("Mesh is not running")
        val actions = mesh.shedMemoryPressure()
        if (actions.isNotEmpty()) {
            addLog("SHED", actions.joinToString())
            return CommandResult.Success("Shed: ${actions.joinToString()}")
        }
        addLog("SHED", "No memory pressure to shed")
        return CommandResult.Success("No memory pressure to shed")
    }

    // ── Power & config commands ──────────────────────────────────

    private fun cmdApplyPreset(cmd: MeshCommand.ApplyPreset): CommandResult {
        val wasRunning = _state.value.isRunning
        if (wasRunning) mesh.stop()
        collectorJob?.cancel()
        collectorJob = null

        val newConfig = when (cmd.preset) {
            "largePayloadHighThroughput" -> MeshLinkConfig.largePayloadHighThroughput { diagnosticsEnabled = true }
            "minimalResourceUsage" -> MeshLinkConfig.minimalResourceUsage { diagnosticsEnabled = true }
            "minimalOverhead" -> MeshLinkConfig.minimalOverhead { diagnosticsEnabled = true }
            else -> MeshLinkConfig.smallPayloadLowLatency { diagnosticsEnabled = true }
        }
        currentConfig = newConfig
        transport = transportFactory()
        mesh = MeshLink(
            transport, newConfig, crypto = crypto,
            l2capChannelFactory = l2capChannelFactory, localL2capPsm = localL2capPsm
        )
        _state.update { s ->
            s.copy(
                currentPreset = cmd.preset,
                configSummary = configSnapshot(newConfig),
                isRunning = false,
                isPaused = false,
                health = null,
                peers = emptyList(),
                activeTransfers = emptyList()
            )
        }
        addLog("CONFIG", "Applied preset: ${cmd.preset}")
        if (wasRunning) {
            val startResult = cmdStart()
            if (startResult is CommandResult.Error) return startResult
        }
        return CommandResult.Success("Applied preset: ${cmd.preset}")
    }

    private fun cmdUpdateBattery(cmd: MeshCommand.UpdateBattery): CommandResult {
        if (!requireRunning()) return CommandResult.Error("Mesh is not running")
        mesh.updateBattery(cmd.percent, cmd.charging)
        addLog("BATTERY", "${cmd.percent}%${if (cmd.charging) " ⚡" else ""}")
        return CommandResult.Success("Battery: ${cmd.percent}%${if (cmd.charging) " ⚡" else ""}")
    }

    private fun cmdSetPowerMode(cmd: MeshCommand.SetPowerMode): CommandResult {
        if (!requireRunning()) return CommandResult.Error("Mesh is not running")
        val mode = cmd.mode?.let {
            try {
                PowerMode.valueOf(it.uppercase())
            } catch (_: IllegalArgumentException) {
                return CommandResult.Error("Invalid power mode: ${cmd.mode}")
            }
        }
        mesh.setCustomPowerMode(mode)
        addLog("POWER", "Power mode: ${mode?.name ?: "Auto"}")
        return CommandResult.Success("Power mode: ${mode?.name ?: "Auto"}")
    }

    // ── Bluetooth state (called by platform layer) ───────────────

    /** Update Bluetooth availability. Called by the platform adapter layer. */
    fun updateBluetoothState(available: Boolean) {
        val was = _state.value.bluetoothAvailable
        _state.update { it.copy(bluetoothAvailable = available) }
        if (!available && was && _state.value.isRunning) {
            cmdStop()
            addLog("BLUETOOTH", "Adapter offline — mesh stopped")
            _events.tryEmit(MeshEvent.BluetoothStateChanged(false))
        } else if (available && !was) {
            addLog("BLUETOOTH", "Adapter back online")
            _events.tryEmit(MeshEvent.BluetoothStateChanged(true))
        }
    }

    // ── Flow collectors ──────────────────────────────────────────

    private fun launchCollectors(scope: CoroutineScope) {
        scope.launch {
            mesh.peers.collect { event ->
                when (event) {
                    is PeerEvent.Found -> {
                        val hex = event.peerId.toHex()
                        addLog("FOUND", "Peer $hex")
                        _events.tryEmit(MeshEvent.PeerFound(hex))
                        refreshPeers()
                    }
                    is PeerEvent.Lost -> {
                        val hex = event.peerId.toHex()
                        addLog("LOST", "Peer $hex")
                        _events.tryEmit(MeshEvent.PeerLost(hex))
                        refreshPeers()
                    }
                }
            }
        }
        scope.launch {
            mesh.messages.collect { msg ->
                val senderHex = msg.senderId.toHex()
                val parsed = parseFileEnvelope(msg.payload)
                if (parsed != null) {
                    addLog("FILE", "From $senderHex: ${parsed.first} (${formatBytes(parsed.second.size)})")
                    _events.tryEmit(MeshEvent.FileReceived(senderHex, parsed.first, parsed.second.size))
                } else {
                    val text = msg.payload.decodeToString()
                    addLog("MESSAGE", "From $senderHex: $text")
                    _events.tryEmit(MeshEvent.MessageReceived(senderHex, text))
                }
            }
        }
        scope.launch {
            mesh.deliveryConfirmations.collect { id ->
                addLog("DELIVERED", "Message ${id.hex.take(8)}… confirmed")
                _state.update { s ->
                    s.copy(activeTransfers = s.activeTransfers.map {
                        if (it.messageIdHex == id.hex) it.copy(isComplete = true, fraction = 1f) else it
                    })
                }
                _events.tryEmit(MeshEvent.Delivered(id.hex))
            }
        }
        scope.launch {
            mesh.transferProgress.collect { tp ->
                _state.update { s ->
                    val existing = s.activeTransfers.find { it.messageIdHex == tp.messageId.hex }
                    if (existing != null) {
                        s.copy(activeTransfers = s.activeTransfers.map {
                            if (it.messageIdHex == tp.messageId.hex) it.copy(fraction = tp.fraction) else it
                        })
                    } else {
                        s.copy(activeTransfers = s.activeTransfers + TransferSnapshot(
                            tp.messageId.hex, "Transfer", tp.fraction
                        ))
                    }
                }
                _events.tryEmit(MeshEvent.TransferProgress(tp.messageId.hex, tp.fraction))
            }
        }
        scope.launch {
            mesh.transferFailures.collect { fail ->
                addLog("TX FAIL", "${fail.messageId.hex.take(8)}… reason=${fail.reason}")
                _state.update { s ->
                    s.copy(activeTransfers = s.activeTransfers.map {
                        if (it.messageIdHex == fail.messageId.hex) {
                            it.copy(isFailed = true, failureReason = fail.reason.name)
                        } else {
                            it
                        }
                    })
                }
                _events.tryEmit(MeshEvent.TransferFailed(fail.messageId.hex, fail.reason.name))
            }
        }
        scope.launch {
            mesh.keyChanges.collect { kc ->
                val hex = kc.peerId.toHex()
                addLog("KEY CHANGE", "Peer $hex — verify fingerprint!")
                _events.tryEmit(MeshEvent.KeyChanged(hex))
            }
        }
        scope.launch {
            mesh.meshHealthFlow.collect { h ->
                val snapshot = HealthSnapshot(
                    connectedPeers = h.connectedPeers,
                    reachablePeers = h.reachablePeers,
                    powerMode = h.powerMode.name,
                    activeTransfers = h.activeTransfers,
                    bufferPercent = h.bufferUtilizationPercent,
                    ownBufferUtil = h.ownBufferUtilization.toDouble(),
                    relayBufferUtil = h.relayBufferUtilization.toDouble(),
                    relayQueueSize = h.relayQueueSize,
                    avgRouteCost = h.avgRouteCost
                )
                _state.update { it.copy(health = snapshot) }
                _events.tryEmit(MeshEvent.HealthUpdate(snapshot))
            }
        }
        scope.launch {
            mesh.diagnosticEvents.collect { evt ->
                bufferDiagnosticEvent(evt)

                if (evt.severity == Severity.ERROR || evt.severity == Severity.FATAL) {
                    val code = evt.code.displayName()
                    val detail = evt.payload["message"]?.toString() ?: ""
                    addLog("DIAG", code)
                    _events.tryEmit(MeshEvent.DiagnosticAlert(evt.severity.name, code, detail))
                }
            }
        }
    }

    // ── Helpers ──────────────────────────────────────────────────

    /**
     * Append [event] to the diagnostic ring buffer, evicting the oldest entry when
     * [MAX_DIAGNOSTIC_BUFFER] is reached. Thread-safe via [diagnosticBufferLock].
     *
     * Visible as `internal` to allow direct testing without the coroutine collector.
     */
    internal fun bufferDiagnosticEvent(event: DiagnosticEvent) {
        diagnosticBufferLock.withLock {
            if (_diagnosticBuffer.size >= MAX_DIAGNOSTIC_BUFFER) {
                _diagnosticBuffer.removeFirst()
            }
            _diagnosticBuffer.addLast(event)
        }
    }

    private fun drainDiagnosticBuffer(): List<DiagnosticEvent> = diagnosticBufferLock.withLock {
        val events = _diagnosticBuffer.toList()
        _diagnosticBuffer.clear()
        events
    }

    private fun requireRunning(): Boolean = _state.value.isRunning

    private fun addLog(tag: String, message: String) {
        val entry = LogEntry(clock(), tag, message)
        _state.update { s ->
            val log = if (s.eventLog.size >= maxLogLines) {
                s.eventLog.drop(1) + entry
            } else {
                s.eventLog + entry
            }
            s.copy(eventLog = log)
        }
    }

    private fun refreshPeers() {
        val details = mesh.allPeerDetails()
        _state.update { s ->
            s.copy(peers = details.map { d ->
                PeerSnapshot(
                    idHex = d.peerIdHex,
                    presenceState = d.presenceState.name,
                    isDirect = d.isDirectNeighbor,
                    routeNextHop = d.routeNextHop,
                    routeCost = d.routeCost,
                    routeSeqNum = d.routeSequenceNumber,
                    publicKeyHex = d.publicKeyHex,
                    failureRate = d.nextHopFailureRate,
                    failureCount = d.nextHopFailureCount
                )
            })
        }
    }

    private fun formatTimestamp(ms: Long): String {
        val totalSec = ms / 1000
        val h = (totalSec / 3600) % 24
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return "${h.pad2()}:${m.pad2()}:${s.pad2()}"
    }

    /** Initialize the config summary in state. Call after construction. */
    init {
        _state.update { it.copy(configSummary = configSnapshot(currentConfig)) }
    }

    private companion object {
        /** Max diagnostic events buffered for on-demand drain. */
        const val MAX_DIAGNOSTIC_BUFFER = 256
    }
}

/** Human-readable label: `RATE_LIMIT_HIT` → `"rate limit hit"`. */
private fun DiagnosticCode.displayName(): String = name.lowercase().replace('_', ' ')

internal fun configSnapshot(config: MeshLinkConfig): ConfigSnapshot = ConfigSnapshot(
    maxMessageSize = config.maxMessageSize,
    bufferCapacity = config.bufferCapacity,
    mtu = config.mtu,
    maxHops = config.maxHops.toInt(),
    broadcastTtl = config.broadcastTtl.toInt(),
    diagnosticsEnabled = config.diagnosticsEnabled
)
