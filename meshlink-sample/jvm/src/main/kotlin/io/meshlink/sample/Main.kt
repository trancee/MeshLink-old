package io.meshlink.sample

import io.meshlink.config.MeshLinkConfig
import io.meshlink.crypto.CryptoProvider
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
import io.meshlink.sample.Ansi.YELLOW
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Interactive JVM terminal UI for MeshLink.
 *
 * Thin rendering shell over [MeshController] — all state management,
 * flow collection, and command logic lives in the shared module.
 *
 * Uses BlueZ D-Bus API via dbus-java for real BLE on Linux.
 */
fun main() {
    val transport = JvmBleTransport()
    val config = MeshLinkConfig.smallPayloadLowLatency { diagnosticsEnabled = true }

    // Start L2CAP server to get a dynamically assigned PSM.
    // The PSM is advertised in the BLE payload so peers can connect directly.
    val l2capServer = JvmL2capChannel.startServer()
    val localPsm = l2capServer?.second ?: 0
    if (localPsm > 0) {
        println("  ${Ansi.GREEN}\u2714${Ansi.RESET} L2CAP server started (PSM=$localPsm)")
    } else {
        println("  ${Ansi.YELLOW}\u26A0${Ansi.RESET} L2CAP server not available (GATT-only)")
    }

    val controller = MeshController(
        transportFactory = { transport },
        initialConfig = config,
        crypto = CryptoProvider(),
        l2capChannelFactory = { peerId, psm ->
            val addr = transport.resolveBleAddress(peerId) ?: return@MeshController null
            JvmL2capChannel.connect(
                bdaddr = addr,
                psm = psm,
                scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
            )
        },
        localL2capPsm = { localPsm }
    )

    print(CLEAR_SCREEN)
    printBanner()

    // Pre-flight BLE permissions check
    val perms = transport.checkPermissions()
    if (!perms.allOk) {
        println("  ${RED}${BOLD}BLE Permission Check Failed$RESET\n")
        for (err in perms.errors) {
            println("  ${RED}\u2718$RESET $err")
        }
        println()
        println("  ${DIM}Ensure bluetoothd is running:$RESET")
        println("  ${GREEN}sudo systemctl start bluetooth$RESET")
        println()
        return
    }
    println("  ${GREEN}\u2714$RESET BLE permissions OK")
    for (warn in perms.warnings) {
        println("  ${YELLOW}\u26A0$RESET $warn")
    }
    println()

    transport.startAdapterMonitoring()

    runBlocking {
        controller.attachScope(this)

        val adapterJob = launch(Dispatchers.IO) {
            transport.adapterEnabled.collect { enabled ->
                controller.updateBluetoothState(enabled)
            }
        }

        val eventJob = launch {
            controller.events.collect { event -> renderEvent(event) }
        }

        val refreshJob = launch(Dispatchers.IO) {
            while (isActive) {
                delay(5000)
                val h = controller.state.value.health ?: continue
                printLogLine(
                    "${BRIGHT_BLACK}HEALTH$RESET",
                    "peers=${h.connectedPeers} buf=${h.bufferPercent}% " +
                        "mode=${h.powerMode.take(4)} transfers=${h.activeTransfers}"
                )
            }
        }

        printHelp()
        commandLoop(controller)

        adapterJob.cancelAndJoin()
        eventJob.cancelAndJoin()
        refreshJob.cancelAndJoin()
    }

    transport.stopAdapterMonitoring()
}

// ── Command parsing ──────────────────────────────────────────────

private fun commandLoop(controller: MeshController) {
    while (true) {
        printPrompt(controller.state.value)
        val line = readlnOrNull()?.trim() ?: break
        if (line.isBlank()) continue

        val parts = line.split(" ", limit = 2)
        val cmd = parts[0].lowercase()
        val arg = parts.getOrNull(1)?.trim().orEmpty()

        when (cmd) {
            "help", "?" -> printHelp()
            "clear" -> { print(CLEAR_SCREEN); printBanner() }
            "quit", "q", "exit" -> {
                if (controller.state.value.isRunning) controller.execute(MeshCommand.Stop)
                println("\n  ${DIM}Goodbye.$RESET\n")
                return
            }
            else -> {
                val command = parseCommand(cmd, arg)
                if (command != null) {
                    renderResult(controller.execute(command))
                } else {
                    println("  ${RED}Unknown command: $cmd$RESET — type ${BOLD}help$RESET for commands")
                }
            }
        }
    }
}

/** Map terminal input to a [MeshCommand], or null if unrecognized. */
private fun parseCommand(cmd: String, arg: String): MeshCommand? = when (cmd) {
    "start" -> MeshCommand.Start
    "stop" -> MeshCommand.Stop
    "pause" -> MeshCommand.Pause
    "resume" -> MeshCommand.Resume
    "send", "s" -> parseSend(arg)
    "broadcast", "bc" -> if (arg.isNotBlank()) MeshCommand.Broadcast(arg) else null
    "peers", "p" -> MeshCommand.ListPeers
    "peer" -> if (arg.isNotBlank()) MeshCommand.PeerDetail(arg) else null
    "health", "h" -> MeshCommand.Health
    "diag", "d" -> MeshCommand.Diagnostics
    "log", "l" -> MeshCommand.ShowLog(arg.toIntOrNull() ?: 20)
    "config", "c" -> MeshCommand.Config
    "rotate" -> MeshCommand.RotateIdentity
    "sweep" -> MeshCommand.Sweep
    "shed" -> MeshCommand.ShedMemory
    "preset" -> if (arg.isNotBlank()) MeshCommand.ApplyPreset(arg) else null
    "power" -> MeshCommand.SetPowerMode(arg.ifBlank { null })
    else -> null
}

private fun parseSend(arg: String): MeshCommand? {
    val parts = arg.split(" ", limit = 2)
    if (parts.size < 2 || parts[0].length != 24) return null
    return MeshCommand.Send(parts[0], parts[1])
}

// ── Rendering ────────────────────────────────────────────────────

private fun renderResult(result: CommandResult) {
    when (result) {
        is CommandResult.Success -> printLogLine("${GREEN}OK$RESET", result.message)
        is CommandResult.Error -> println("  ${RED}${result.message}$RESET")
        is CommandResult.Data -> {
            println("\n  ${BOLD}${UNDERLINE}${result.label}$RESET")
            for (line in result.lines) println("    $line")
            println()
        }
    }
}

private fun renderEvent(event: MeshEvent) {
    when (event) {
        is MeshEvent.PeerFound -> printLogLine("${GREEN}FOUND$RESET", "Peer ${colorPeerId(event.peerIdHex)}")
        is MeshEvent.PeerLost -> printLogLine("${RED}LOST$RESET", "Peer ${colorPeerId(event.peerIdHex)}")
        is MeshEvent.MessageReceived ->
            printLogLine("${CYAN}MESSAGE$RESET", "From ${colorPeerId(event.senderHex)}: ${event.text}")
        is MeshEvent.FileReceived ->
            printLogLine("${MAGENTA}FILE$RESET", "From ${colorPeerId(event.senderHex)}: ${event.fileName} (${event.size} B)")
        is MeshEvent.Delivered ->
            printLogLine("${GREEN}DELIVERED$RESET", "Message ${event.messageIdHex.take(8)}… confirmed")
        is MeshEvent.TransferProgress -> {
            val pct = (event.fraction * 100).toInt()
            printLogLine("${BLUE}TRANSFER$RESET", "${event.messageIdHex.take(8)}… ${progressBar(pct, 20)} $pct%")
        }
        is MeshEvent.TransferFailed ->
            printLogLine("${RED}TX FAIL$RESET", "${event.messageIdHex.take(8)}… reason=${event.reason}")
        is MeshEvent.KeyChanged ->
            printLogLine("${BRIGHT_YELLOW}KEY CHANGE$RESET", "Peer ${colorPeerId(event.peerIdHex)} — verify fingerprint!")
        is MeshEvent.BluetoothStateChanged -> {
            if (event.available) {
                printLogLine("${GREEN}BLUETOOTH$RESET", "Adapter back online")
            } else {
                printLogLine("${RED}BLUETOOTH$RESET", "Adapter offline — mesh stopped")
            }
        }
        is MeshEvent.HealthUpdate -> {} // handled by periodic refresh
        is MeshEvent.DiagnosticAlert ->
            printLogLine("${BRIGHT_RED}DIAG$RESET", "${event.code} ${event.detail}")
    }
}

// ── Static UI ────────────────────────────────────────────────────

private fun printBanner() {
    println()
    println("  $BG_BLUE$BRIGHT_WHITE$BOLD                                               $RESET")
    println("  $BG_BLUE$BRIGHT_WHITE$BOLD   ╔═══════════════════════════════════════╗   $RESET")
    println("  $BG_BLUE$BRIGHT_WHITE$BOLD   ║         MeshLink  ·  JVM TUI          ║   $RESET")
    println("  $BG_BLUE$BRIGHT_WHITE$BOLD   ╚═══════════════════════════════════════╝   $RESET")
    println("  $BG_BLUE$BRIGHT_WHITE$BOLD                                               $RESET")
    println()
    println("  ${DIM}BLE mesh messaging — encrypted, serverless, multi-hop$RESET")
    println("  ${DIM}Uses BlueZ D-Bus API via dbus-java on Linux.$RESET")
    println("  ${DIM}Type ${BOLD}start$RESET${DIM} to begin.$RESET")
    println()
}

private fun printHelp() {
    println("  ${BOLD}${UNDERLINE}Commands$RESET\n")
    helpCmd("start", "", "Start the mesh (BLE scanning + advertising)")
    helpCmd("stop", "", "Stop the mesh")
    helpCmd("send", "<peer-id> <msg>", "Send a direct message")
    helpCmd("broadcast", "<msg>", "Broadcast to all reachable peers")
    helpCmd("peers", "", "List discovered peers")
    helpCmd("peer", "<id-prefix>", "Show detailed peer info")
    helpCmd("health", "", "Show mesh health snapshot")
    helpCmd("diag", "", "Drain and show diagnostic events")
    helpCmd("log", "[n]", "Show last n event log entries (default 20)")
    helpCmd("config", "", "Show active configuration")
    helpCmd("pause", "", "Pause outgoing traffic")
    helpCmd("resume", "", "Resume from pause")
    helpCmd("rotate", "", "Rotate local identity key")
    helpCmd("sweep", "", "Sweep stale transfers and pending messages")
    helpCmd("shed", "", "Shed memory pressure")
    helpCmd("preset", "<name>", "Apply config preset")
    helpCmd("power", "[mode]", "Set power mode (or blank for auto)")
    helpCmd("clear", "", "Clear the screen")
    helpCmd("help", "", "Show this help")
    helpCmd("quit", "", "Stop mesh and exit")
    println("\n  ${DIM}Shortcuts: s=send, bc=broadcast, p=peers, h=health, d=diag, l=log, c=config, q=quit$RESET\n")
}

private fun helpCmd(name: String, args: String, desc: String) {
    val argStr = if (args.isNotEmpty()) " $YELLOW$args$RESET" else ""
    println("    $GREEN$BOLD$name$RESET$argStr ${DIM}— $desc$RESET")
}

private fun printPrompt(state: MeshState) {
    val indicator = when {
        state.isRunning && !state.bluetoothAvailable -> "${DIM}●$RESET"
        !state.isRunning -> "${RED}●$RESET"
        state.isPaused -> "${YELLOW}●$RESET"
        else -> "${GREEN}●$RESET"
    }
    print("  $indicator ${BOLD}meshlink>$RESET ")
}

private fun printLogLine(tag: String, message: String) {
    val ts = formatTimestamp(io.meshlink.util.currentTimeMillis())
    println("\r  $BRIGHT_BLACK$ts$RESET  $tag  $message")
}

private fun colorPeerId(hex: String): String =
    "$BRIGHT_CYAN${hex.take(8)}$DIM${hex.drop(8)}$RESET"

private fun formatTimestamp(ms: Long): String {
    val totalSec = ms / 1000
    val h = (totalSec / 3600) % 24
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return "${h.pad2()}:${m.pad2()}:${s.pad2()}"
}
