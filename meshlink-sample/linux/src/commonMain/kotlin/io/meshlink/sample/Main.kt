package io.meshlink.sample

import io.meshlink.MeshLink
import io.meshlink.config.MeshLinkConfig
import io.meshlink.crypto.CryptoProvider
import io.meshlink.diagnostics.MeshHealthSnapshot
import io.meshlink.diagnostics.Severity
import io.meshlink.model.PeerEvent
import io.meshlink.model.SendResult
import io.meshlink.power.PowerMode
import io.meshlink.routing.PresenceState
import io.meshlink.sample.Ansi.BG_BLUE
import io.meshlink.sample.Ansi.BOLD
import io.meshlink.sample.Ansi.BRIGHT_BLACK
import io.meshlink.sample.Ansi.BRIGHT_CYAN
import io.meshlink.sample.Ansi.BRIGHT_RED
import io.meshlink.sample.Ansi.BRIGHT_WHITE
import io.meshlink.sample.Ansi.BRIGHT_YELLOW
import io.meshlink.sample.Ansi.BLUE
import io.meshlink.sample.Ansi.CLEAR_SCREEN
import io.meshlink.sample.Ansi.CYAN
import io.meshlink.sample.Ansi.DIM
import io.meshlink.sample.Ansi.GREEN
import io.meshlink.sample.Ansi.MAGENTA
import io.meshlink.sample.Ansi.RED
import io.meshlink.sample.Ansi.RESET
import io.meshlink.sample.Ansi.UNDERLINE
import io.meshlink.sample.Ansi.WHITE
import io.meshlink.sample.Ansi.YELLOW
import io.meshlink.transport.LinuxBleTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Interactive Linux terminal UI for MeshLink.
 *
 * Features an ANSI-colored interface with a live status bar, scrolling
 * event log, and an interactive command prompt for sending messages,
 * viewing peers, inspecting diagnostics, and controlling the mesh.
 *
 * Targets: linuxX64, linuxArm64 (Raspberry Pi, ARM servers).
 */
fun main() {
    val tui = MeshTui()
    tui.run()
}

private class MeshTui {
    private val eventLog = mutableListOf<String>()
    private val maxLogLines = 200
    private var lastHealth: MeshHealthSnapshot? = null
    private var meshStarted = false
    private var meshPaused = false
    private var bluetoothEnabled = false

    private lateinit var mesh: MeshLink
    private lateinit var transport: LinuxBleTransport
    private lateinit var config: MeshLinkConfig

    private var collectorJobs: List<Job> = emptyList()
    private var refreshJob: Job? = null

    fun run() {
        config = MeshLinkConfig.smallPayloadLowLatency { diagnosticsEnabled = true }
        transport = LinuxBleTransport()
        mesh = MeshLink(transport, config, crypto = CryptoProvider())

        print(CLEAR_SCREEN)
        printBanner()

        // Start adapter monitoring before the command loop so the TUI
        // can show Bluetooth state even before the mesh is started.
        transport.startAdapterMonitoring()

        runBlocking {
            val adapterJob = launch(Dispatchers.IO) {
                transport.adapterEnabled.collect { enabled ->
                    val was = bluetoothEnabled
                    bluetoothEnabled = enabled
                    if (!enabled && was) {
                        if (meshStarted) {
                            mesh.stop()
                            meshStarted = false
                            meshPaused = false
                            refreshJob?.cancel()
                            refreshJob = null
                            collectorJobs.forEach { it.cancel() }
                            collectorJobs = emptyList()
                            lastHealth = null
                        }
                        logEvent("${RED}BLUETOOTH", "Adapter offline \u2014 mesh stopped")
                    } else if (enabled && !was) {
                        logEvent("${GREEN}BLUETOOTH", "Adapter back online")
                    }
                }
            }

            printHelp()
            commandLoop(this)

            adapterJob.cancelAndJoin()
            refreshJob?.cancelAndJoin()
            collectorJobs.forEach { it.cancelAndJoin() }
        }

        transport.stopAdapterMonitoring()
    }

    private fun commandLoop(scope: CoroutineScope) {
        while (true) {
            printPrompt()
            val line = readlnOrNull()?.trim() ?: break
            if (line.isBlank()) continue

            val parts = line.split(" ", limit = 2)
            val cmd = parts[0].lowercase()
            val arg = parts.getOrNull(1)?.trim().orEmpty()

            when (cmd) {
                "start" -> cmdStart(scope)
                "stop" -> cmdStop()
                "send", "s" -> cmdSend(arg)
                "broadcast", "bc" -> cmdBroadcast(arg)
                "peers", "p" -> cmdPeers()
                "peer" -> cmdPeerDetail(arg)
                "health", "h" -> cmdHealth()
                "diag", "d" -> cmdDiagnostics()
                "log", "l" -> cmdShowLog(arg)
                "config", "c" -> cmdConfig()
                "pause" -> cmdPause()
                "resume" -> cmdResume()
                "rotate" -> cmdRotateIdentity()
                "sweep" -> cmdSweep()
                "help", "?" -> printHelp()
                "clear" -> { print(CLEAR_SCREEN); printBanner() }
                "quit", "q", "exit" -> {
                    if (meshStarted) cmdStop()
                    println("\n  ${DIM}Goodbye.$RESET\n")
                    return
                }
                else -> println("  ${RED}Unknown command: $cmd$RESET — type ${BOLD}help$RESET for commands")
            }
        }
    }

    // ── Commands ──────────────────────────────────────────────────────

    private fun cmdStart(scope: CoroutineScope) {
        if (meshStarted) {
            println("  ${DIM}Mesh is already running.$RESET")
            return
        }
        if (!transport.adapterEnabled.value) {
            println("  ${RED}Bluetooth is not available.$RESET Enable it and try again.")
            return
        }
        mesh.start()
            .onSuccess {
                meshStarted = true
                collectorJobs = launchCollectors(scope)
                refreshJob = launchStatusRefresh(scope)
                logEvent("${GREEN}STARTED", "Mesh active \u2014 local peer: ${formatPeerId(transport.localPeerId)}")
            }
            .onFailure { logEvent("${RED}ERROR", "Start failed: ${it.message}") }
    }

    private fun cmdStop() {
        if (!meshStarted) {
            println("  ${DIM}Mesh is not running.$RESET")
            return
        }
        mesh.stop()
        meshStarted = false
        meshPaused = false
        refreshJob?.cancel()
        refreshJob = null
        collectorJobs.forEach { it.cancel() }
        collectorJobs = emptyList()
        lastHealth = null
        logEvent("${YELLOW}STOPPED", "Mesh stopped")
    }

    private fun requireRunning(): Boolean {
        if (!meshStarted) {
            println("  ${RED}Mesh is not running.$RESET Type ${BOLD}start$RESET first.")
            return false
        }
        return true
    }

    private fun cmdSend(arg: String) {
        if (!requireRunning()) return
        val parts = arg.split(" ", limit = 2)
        if (parts.size < 2 || parts[0].length != 24) {
            println("  ${YELLOW}Usage:$RESET send <24-hex-char-peer-id> <message>")
            println("  ${DIM}Example: send 0102030405060708090a0b0c Hello there$RESET")
            return
        }
        val peerId = hexToBytes(parts[0])
        if (peerId == null) {
            println("  ${RED}Invalid hex peer ID$RESET")
            return
        }
        val payload = parts[1].encodeToByteArray()
        mesh.send(peerId, payload)
            .onSuccess { result ->
                when (result) {
                    is SendResult.Sent -> logEvent(
                        "${GREEN}SENT",
                        "To ${formatPeerId(peerId)}: ${parts[1]} ${DIM}(id: ${result.messageId.hex.take(8)}…)$RESET"
                    )
                    is SendResult.Queued -> logEvent(
                        "${YELLOW}QUEUED",
                        "To ${formatPeerId(peerId)}: ${parts[1]} ${DIM}(${result.reason})$RESET"
                    )
                }
            }
            .onFailure { logEvent("${RED}SEND FAIL", it.message ?: "unknown error") }
    }

    private fun cmdBroadcast(arg: String) {
        if (!requireRunning()) return
        if (arg.isBlank()) {
            println("  ${YELLOW}Usage:$RESET broadcast <message>")
            return
        }
        mesh.broadcast(arg.encodeToByteArray(), maxHops = config.broadcastTtl)
            .onSuccess { id -> logEvent("${MAGENTA}BROADCAST", "$arg ${DIM}(id: ${id.hex.take(8)}…)$RESET") }
            .onFailure { logEvent("${RED}BCAST FAIL", it.message ?: "unknown error") }
    }

    private fun cmdPeers() {
        if (!requireRunning()) return
        val peers = mesh.allPeerDetails()
        if (peers.isEmpty()) {
            println("  ${DIM}No peers discovered yet.$RESET")
            return
        }
        println()
        println("  ${BOLD}${UNDERLINE}Peer ID$RESET  ${BOLD}${UNDERLINE}State$RESET        " +
            "${BOLD}${UNDERLINE}Direct$RESET  ${BOLD}${UNDERLINE}Route$RESET        " +
            "${BOLD}${UNDERLINE}Cost$RESET      ${BOLD}${UNDERLINE}Failures$RESET")
        for (peer in peers) {
            val stateColor = when (peer.presenceState) {
                PresenceState.CONNECTED -> GREEN
                PresenceState.DISCONNECTED -> YELLOW
                PresenceState.GONE -> RED
            }
            val direct = if (peer.isDirectNeighbor) "${GREEN}yes$RESET" else "${DIM}no$RESET"
            val route = peer.routeNextHop?.take(8)?.let { "$it…" } ?: "${DIM}—$RESET"
            val cost = peer.routeCost?.let { "%.2f".formatDouble(it) } ?: "${DIM}—$RESET"
            val failures = if (peer.nextHopFailureCount > 0) {
                "${YELLOW}${peer.nextHopFailureCount}$RESET"
            } else {
                "${DIM}0$RESET"
            }
            println(
                "  $BRIGHT_WHITE${peer.peerIdHex.take(8)}…$RESET  " +
                    "$stateColor${peer.presenceState.name.padEnd(12)}$RESET  " +
                    "${direct.padVisual(8)}  ${route.padVisual(12)}  " +
                    "${cost.padVisual(8)}  $failures"
            )
        }
        println()
    }

    private fun cmdPeerDetail(arg: String) {
        if (!requireRunning()) return
        if (arg.isBlank()) {
            println("  ${YELLOW}Usage:$RESET peer <peer-id-hex-prefix>")
            return
        }
        val match = mesh.allPeerDetails().find { it.peerIdHex.startsWith(arg, ignoreCase = true) }
        if (match == null) {
            println("  ${RED}No peer matching '$arg'$RESET")
            return
        }
        println("\n  ${BOLD}${UNDERLINE}Peer Detail$RESET")
        field("Peer ID", match.peerIdHex)
        field("State", colorPresence(match.presenceState))
        field("Direct Neighbor", if (match.isDirectNeighbor) "${GREEN}yes$RESET" else "no")
        field("Route Next Hop", match.routeNextHop ?: "${DIM}none$RESET")
        field("Route Cost", match.routeCost?.let { "%.4f".formatDouble(it) } ?: "${DIM}—$RESET")
        field("Route Seq#", match.routeSequenceNumber?.toString() ?: "${DIM}—$RESET")
        field("Public Key", match.publicKeyHex?.let { "${it.take(16)}…" } ?: "${DIM}unknown$RESET")
        field("Failure Rate", "%.1f%%".formatDouble(match.nextHopFailureRate * 100.0))
        field("Failure Count", "${match.nextHopFailureCount}")
        val fp = mesh.peerFingerprint(match.peerIdHex)
        if (fp != null) field("Fingerprint", fp)
        println()
    }

    private fun cmdHealth() {
        if (!requireRunning()) return
        val h = mesh.meshHealth()
        println("\n  ${BOLD}${UNDERLINE}Mesh Health$RESET")
        field("Connected Peers", colorCount(h.connectedPeers))
        field("Reachable Peers", colorCount(h.reachablePeers))
        field("Power Mode", colorPowerMode(h.powerMode))
        field("Active Transfers", "${h.activeTransfers}")
        field("Buffer Util", progressBar(h.bufferUtilizationPercent, 30))
        field("Own Buffer", progressBar((h.ownBufferUtilization * 100).toInt(), 30))
        field("Relay Buffer", progressBar((h.relayBufferUtilization * 100).toInt(), 30))
        field("Relay Queue", "${h.relayQueueSize}")
        field("Avg Route Cost", "%.4f".formatDouble(h.avgRouteCost))
        println()
    }

    private fun cmdDiagnostics() {
        if (!requireRunning()) return
        val events = mesh.drainDiagnostics()
        if (events.isEmpty()) {
            println("  ${DIM}No buffered diagnostic events.$RESET")
            return
        }
        println("\n  ${BOLD}${UNDERLINE}Diagnostics$RESET ${DIM}(${events.size} events)$RESET")
        for (evt in events.takeLast(20)) {
            val sevColor = when (evt.severity) {
                Severity.INFO -> CYAN
                Severity.WARN -> YELLOW
                Severity.ERROR -> RED
                Severity.FATAL -> BRIGHT_RED
            }
            val code = evt.code.name.lowercase().replace('_', ' ')
            val extra = if (evt.payload.isNotEmpty()) {
                " ${DIM}${evt.payload.entries.joinToString { "${it.key}=${it.value}" }}$RESET"
            } else {
                ""
            }
            println("  $sevColor${evt.severity.name.padEnd(5)}$RESET ${WHITE}$code$RESET$extra")
        }
        println()
    }

    private fun cmdShowLog(arg: String) {
        val count = arg.toIntOrNull() ?: 20
        val lines = eventLog.takeLast(count)
        if (lines.isEmpty()) {
            println("  ${DIM}Event log is empty.$RESET")
            return
        }
        println("\n  ${BOLD}${UNDERLINE}Event Log$RESET ${DIM}(last $count)$RESET")
        for (line in lines) println("  $line")
        println()
    }

    private fun cmdConfig() {
        println("\n  ${BOLD}${UNDERLINE}Active Configuration$RESET")
        field("Max Message Size", "${config.maxMessageSize} bytes")
        field("Buffer Capacity", "${config.bufferCapacity}")
        field("MTU", "${config.mtu}")
        field("Max Hops", "${config.maxHops}")
        field("Broadcast TTL", "${config.broadcastTtl}")
        field("Diagnostics", if (config.diagnosticsEnabled) "${GREEN}on$RESET" else "${DIM}off$RESET")
        val violations = config.validate()
        field("Validation", if (violations.isEmpty()) "${GREEN}OK$RESET" else "${RED}${violations.size} violations$RESET")
        println()
    }

    private fun cmdPause() {
        if (!requireRunning()) return
        if (meshPaused) { println("  ${DIM}Already paused.$RESET"); return }
        mesh.pause()
        meshPaused = true
        logEvent("${YELLOW}PAUSED", "Mesh paused — outgoing messages will be queued")
    }

    private fun cmdResume() {
        if (!requireRunning()) return
        if (!meshPaused) { println("  ${DIM}Not paused.$RESET"); return }
        mesh.resume()
        meshPaused = false
        logEvent("${GREEN}RESUMED", "Mesh resumed")
    }

    private fun cmdRotateIdentity() {
        if (!requireRunning()) return
        mesh.rotateIdentity()
            .onSuccess { logEvent("${CYAN}IDENTITY", "Key rotated successfully") }
            .onFailure { logEvent("${RED}ROTATE FAIL", it.message ?: "unknown error") }
    }

    private fun cmdSweep() {
        if (!requireRunning()) return
        val t = mesh.sweepStaleTransfers(30_000L)
        val r = mesh.sweepStaleReassemblies(30_000L)
        val p = mesh.sweepExpiredPendingMessages()
        logEvent("${CYAN}SWEEP", "transfers=$t reassemblies=$r pending=$p")
    }

    // ── Collectors ───────────────────────────────────────────────────

    private fun launchCollectors(scope: CoroutineScope): List<Job> = listOf(
        scope.launch {
            mesh.peers.collect { event ->
                when (event) {
                    is PeerEvent.Found -> logEvent("${GREEN}FOUND", "Peer ${formatPeerId(event.peerId)}")
                    is PeerEvent.Lost -> logEvent("${RED}LOST", "Peer ${formatPeerId(event.peerId)}")
                }
            }
        },
        scope.launch {
            mesh.messages.collect { msg ->
                logEvent("${CYAN}MESSAGE", "From ${formatPeerId(msg.senderId)}: ${msg.payload.decodeToString()}")
            }
        },
        scope.launch {
            mesh.deliveryConfirmations.collect { id ->
                logEvent("${GREEN}DELIVERED", "Message ${id.hex.take(8)}… confirmed")
            }
        },
        scope.launch {
            mesh.transferProgress.collect { tp ->
                val pct = (tp.fraction * 100).toInt()
                logEvent("${BLUE}TRANSFER", "${tp.messageId.hex.take(8)}… ${progressBar(pct, 20)} $pct%")
            }
        },
        scope.launch {
            mesh.transferFailures.collect { fail ->
                logEvent("${RED}TX FAIL", "${fail.messageId.hex.take(8)}… reason=${fail.reason}")
            }
        },
        scope.launch {
            mesh.keyChanges.collect { kc ->
                logEvent("${BRIGHT_YELLOW}KEY CHANGE", "Peer ${formatPeerId(kc.peerId)} — verify fingerprint!")
            }
        },
        scope.launch { mesh.meshHealthFlow.collect { lastHealth = it } },
        scope.launch {
            mesh.diagnosticEvents.collect { evt ->
                if (evt.severity == Severity.ERROR || evt.severity == Severity.FATAL) {
                    logEvent("${RED}DIAG", evt.code.name.lowercase().replace('_', ' '))
                }
            }
        }
    )

    private fun launchStatusRefresh(scope: CoroutineScope): Job = scope.launch(Dispatchers.IO) {
        while (isActive) {
            delay(5000)
            val h = lastHealth ?: continue
            logEvent(
                "${BRIGHT_BLACK}HEALTH",
                "peers=${h.connectedPeers} buf=${h.bufferUtilizationPercent}% " +
                    "mode=${h.powerMode.name.take(4)} transfers=${h.activeTransfers}"
            )
        }
    }

    // ── Rendering helpers ────────────────────────────────────────────

    private fun printBanner() {
        println()
        println("  $BG_BLUE$BRIGHT_WHITE$BOLD                                                $RESET")
        println("  $BG_BLUE$BRIGHT_WHITE$BOLD   ╔═══════════════════════════════════════╗     $RESET")
        println("  $BG_BLUE$BRIGHT_WHITE$BOLD   ║         MeshLink  ·  Linux TUI        ║     $RESET")
        println("  $BG_BLUE$BRIGHT_WHITE$BOLD   ╚═══════════════════════════════════════╝     $RESET")
        println("  $BG_BLUE$BRIGHT_WHITE$BOLD                                                $RESET")
        println()
        println("  ${DIM}BLE mesh messaging — encrypted, serverless, multi-hop$RESET")
        println("  ${DIM}Type ${BOLD}start$RESET${DIM} to begin.$RESET")
        println()
    }

    private fun printHelp() {
        println("  ${BOLD}${UNDERLINE}Commands$RESET\n")
        cmd("start", "", "Start the mesh (BLE scanning + advertising)")
        cmd("stop", "", "Stop the mesh")
        cmd("send", "<peer-id> <msg>", "Send a direct message")
        cmd("broadcast", "<msg>", "Broadcast to all reachable peers")
        cmd("peers", "", "List discovered peers")
        cmd("peer", "<id-prefix>", "Show detailed peer info")
        cmd("health", "", "Show mesh health snapshot")
        cmd("diag", "", "Drain and show diagnostic events")
        cmd("log", "[n]", "Show last n event log entries (default 20)")
        cmd("config", "", "Show active configuration")
        cmd("pause", "", "Pause outgoing traffic")
        cmd("resume", "", "Resume from pause")
        cmd("rotate", "", "Rotate local identity key")
        cmd("sweep", "", "Sweep stale transfers and pending messages")
        cmd("clear", "", "Clear the screen")
        cmd("help", "", "Show this help")
        cmd("quit", "", "Stop mesh and exit")
        println("\n  ${DIM}Shortcuts: s=send, bc=broadcast, p=peers, h=health, d=diag, l=log, c=config, q=quit$RESET\n")
    }

    private fun cmd(name: String, args: String, desc: String) {
        val argStr = if (args.isNotEmpty()) " $YELLOW$args$RESET" else ""
        println("    $GREEN$BOLD$name$RESET$argStr ${DIM}— $desc$RESET")
    }

    private fun printPrompt() {
        val indicator = when {
            meshStarted && !bluetoothEnabled -> "${DIM}●$RESET"
            !meshStarted -> "${RED}●$RESET"
            meshPaused -> "${YELLOW}●$RESET"
            else -> "${GREEN}●$RESET"
        }
        print("  $indicator ${BOLD}meshlink>$RESET ")
    }

    private fun field(label: String, value: String) {
        println("    ${BRIGHT_BLACK}${label.padEnd(18)}$RESET $value")
    }

    private fun colorPowerMode(mode: PowerMode): String = when (mode) {
        PowerMode.PERFORMANCE -> "${GREEN}PERFORMANCE$RESET"
        PowerMode.BALANCED -> "${CYAN}BALANCED$RESET"
        PowerMode.POWER_SAVER -> "${YELLOW}POWER_SAVER$RESET"
    }

    private fun colorPresence(state: PresenceState): String = when (state) {
        PresenceState.CONNECTED -> "${GREEN}CONNECTED$RESET"
        PresenceState.DISCONNECTED -> "${YELLOW}DISCONNECTED$RESET"
        PresenceState.GONE -> "${RED}GONE$RESET"
    }

    private fun colorCount(n: Int): String = when {
        n == 0 -> "${DIM}0$RESET"
        n < 3 -> "${YELLOW}$n$RESET"
        else -> "${GREEN}$n$RESET"
    }

    private fun formatPeerId(id: ByteArray): String {
        val hex = id.toHex()
        return "$BRIGHT_CYAN${hex.take(8)}$DIM${hex.drop(8)}$RESET"
    }

    private fun logEvent(tag: String, message: String) {
        val timestamp = timestampNow()
        val line = "$BRIGHT_BLACK$timestamp$RESET  $tag$RESET  $message"
        eventLog.add(line)
        if (eventLog.size > maxLogLines) eventLog.removeFirst()
        println("\r  $line")
    }

    private fun timestampNow(): String {
        val ms = io.meshlink.util.currentTimeMillis()
        val totalSec = ms / 1000
        val h = (totalSec / 3600) % 24
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return "${h.pad2()}:${m.pad2()}:${s.pad2()}"
    }
}
