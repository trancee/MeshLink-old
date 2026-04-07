package io.meshlink.e2e

import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Captures filtered device logs (logcat / idevicesyslog) during test execution.
 *
 * - **Android**: `adb logcat` filtered to MeshLink tags
 * - **iOS**: `idevicesyslog` filtered to MeshLink process
 *   (requires `libimobiledevice`: `brew install libimobiledevice`)
 *
 * Logs are captured in a background process, then stopped and printed
 * when the flow completes.
 */
object DeviceLogger {

    /**
     * Android logcat tag filters.
     * Format: `TAG:PRIORITY` — V(erbose), D(ebug), I(nfo), W(arn), E(rror)
     * `*:S` silences all other tags.
     */
    private val ANDROID_TAGS = listOf(
        "MeshLink.BLE:V",
        "MeshLink:V",
        "AndroidRuntime:E",
        "*:S"
    )

    data class LogSession(
        val process: Process,
        val outputFuture: CompletableFuture<String>,
        val deviceId: String,
        val platform: String
    ) {
        fun stop(): String {
            process.destroyForcibly()
            return try {
                outputFuture.get(5, TimeUnit.SECONDS)
            } catch (_: Exception) {
                ""
            }
        }
    }

    /**
     * Start capturing filtered logs from a device.
     * Returns a [LogSession] that must be stopped to retrieve output.
     * Returns `null` if the logging tool is not available.
     */
    fun start(platform: String, udid: String): LogSession? {
        val cmd = when (platform) {
            "ios" -> buildIosLogCommand(udid) ?: return null
            else -> buildAndroidLogCommand(udid)
        }

        return try {
            // Clear Android logcat buffer before starting
            if (platform != "ios") {
                ProcessBuilder(listOf("adb", "-s", udid, "logcat", "-c"))
                    .start()
                    .waitFor(5, TimeUnit.SECONDS)
            }

            val process = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()

            val outputFuture = CompletableFuture.supplyAsync {
                process.inputStream.bufferedReader().readText()
            }

            LogSession(process, outputFuture, udid, platform)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Stop a log session, print the captured logs, and save to file.
     */
    fun stopAndPrint(session: LogSession, label: String, saveToFile: File? = null) {
        val logs = session.stop()
        if (logs.isBlank()) return

        val filtered = filterNoise(logs, session.platform)
        if (filtered.isNotBlank()) {
            println()
            println("📱 Device logs [$label] (${session.deviceId}):")
            println("─".repeat(72))
            // Limit console output to avoid flooding
            val lines = filtered.lines()
            if (lines.size > 100) {
                lines.take(50).forEach { println("   $it") }
                println("   ... (${lines.size - 100} lines omitted) ...")
                lines.takeLast(50).forEach { println("   $it") }
            } else {
                lines.forEach { println("   $it") }
            }
            println("─".repeat(72))
        } else if (session.platform == "ios") {
            println()
            println("📱 Device logs [$label] (${session.deviceId}): (empty)")
            println("   ℹ️ Open macOS Console.app → select device → filter: co.touchlab.kermit")
        }

        if (saveToFile != null) {
            saveToFile.parentFile?.mkdirs()
            saveToFile.writeText(logs)
            if (filtered.isNotBlank()) {
                println("   💾 Full log saved: ${saveToFile.absolutePath}")
            }
        }
    }

    // ── Android ─────────────────────────────────────────────────

    private fun buildAndroidLogCommand(udid: String): List<String> {
        return listOf(
            "adb", "-s", udid, "logcat",
            "-v", "time",
            "-T", "1"
        ) + ANDROID_TAGS
    }

    // ── iOS ─────────────────────────────────────────────────────

    private fun buildIosLogCommand(udid: String): List<String>? {
        val available = try {
            val p = ProcessBuilder(listOf("which", "idevicesyslog")).start()
            p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0
        } catch (_: Exception) {
            false
        }
        if (!available) return null

        // The iOS sample app logs via os_log with subsystem "io.meshlink.sample"
        // and category "MeshLink". Filter by process name for reliable capture.
        return listOf(
            "idevicesyslog",
            "-n",                               // WiFi
            "-u", udid,
            "-p", "MeshLinkSample",              // filter by process name
            "-x"                                // exit when device disconnects
        )
    }

    // ── Filtering ───────────────────────────────────────────────

    private fun filterNoise(logs: String, platform: String): String {
        return logs.lines()
            .filter { line ->
                if (line.isBlank()) return@filter false
                if (line.startsWith("--------- beginning of")) return@filter false

                when (platform) {
                    "ios" -> {
                        // -m filter already matches subsystem; remove noise lines
                        !line.startsWith("[connected:") &&
                            !line.startsWith("[disconnected:") &&
                            !line.startsWith("Waiting for device")
                    }
                    else -> {
                        // Android: logcat filters already applied, just remove noise
                        !line.contains("GC_CONCURRENT") &&
                            !line.contains("ViewRootImpl") &&
                            !line.contains("InputMethodManager")
                    }
                }
            }
            .joinToString("\n")
    }
}
