package io.meshlink.e2e

import java.util.concurrent.TimeUnit

/**
 * Discovers physical Android and iOS devices connected to the host machine.
 *
 * - **Android**: parsed from `adb devices` (filters out emulators and offline devices)
 * - **iOS**: parsed from `xcrun xctrace list devices` (filters out simulators)
 *
 * Results are cached for the lifetime of the test run (discovered once in [all]).
 */
object DeviceDiscovery {

    data class Device(
        val platform: String,
        val udid: String,
        val name: String
    ) {
        override fun toString(): String = "$name ($platform, $udid)"
    }

    private val cache: List<Device> by lazy { discoverAll() }

    /** All connected physical devices (Android + iOS). */
    fun all(): List<Device> = cache

    /** Connected Android physical devices. */
    fun android(): List<Device> = cache.filter { it.platform == "android" }

    /** Connected iOS physical devices. */
    fun ios(): List<Device> = cache.filter { it.platform == "ios" }

    /**
     * Randomly select [count] devices from the available pool.
     *
     * @param count           Number of devices to select
     * @param seed            Random seed for reproducibility (null = truly random)
     * @param preferMixed     When true and both platforms are available, try to
     *                        pick at least one device from each platform
     */
    fun randomSelect(
        count: Int,
        seed: Long? = null,
        preferMixed: Boolean = false
    ): List<Device> {
        val available = all()
        require(available.size >= count) {
            "Need $count devices but only ${available.size} connected: $available"
        }

        val random = if (seed != null) kotlin.random.Random(seed) else kotlin.random.Random

        if (preferMixed && count >= 2) {
            val androidDevices = android()
            val iosDevices = ios()

            if (androidDevices.isNotEmpty() && iosDevices.isNotEmpty()) {
                // Pick one from each platform, fill the rest randomly
                val picked = mutableListOf<Device>()
                picked += androidDevices.random(random)
                picked += iosDevices.filter { it.udid != picked[0].udid }.random(random)

                if (count > 2) {
                    val remaining = available.filter { it.udid !in picked.map { p -> p.udid } }
                    picked += remaining.shuffled(random).take(count - 2)
                }
                return picked
            }
        }

        return available.shuffled(random).take(count)
    }

    // ── Discovery implementations ───────────────────────────────

    private fun discoverAll(): List<Device> {
        val devices = mutableListOf<Device>()
        devices += discoverAndroid()
        devices += discoverIos()

        println("🔍 Discovered ${devices.size} physical device(s):")
        devices.forEach { println("   • $it") }

        return devices
    }

    /**
     * Parse `adb devices -l` output:
     * ```
     * List of devices attached
     * ABC123DEF456   device usb:... product:... model:Pixel_8 ...
     * emulator-5554  device ...
     * ```
     *
     * Filters out emulators (serial starting with "emulator-") and
     * non-"device" states (offline, unauthorized, etc.).
     */
    private fun discoverAndroid(): List<Device> {
        val output = exec(listOf("adb", "devices", "-l"), timeoutSeconds = 10)
            ?: return emptyList()

        return output.lines()
            .drop(1) // skip "List of devices attached"
            .filter {
                it.contains("device") &&
                    !it.startsWith("emulator-") &&
                    !it.contains("_adb-tls-connect._tcp") // skip mDNS/TLS duplicates
            }
            .mapNotNull { line ->
                val parts = line.trim().split("\\s+".toRegex())
                val udid = parts.firstOrNull() ?: return@mapNotNull null
                if (udid.isBlank() || udid.startsWith("*")) return@mapNotNull null

                // Extract model name from "model:Pixel_8" if present
                val model = parts.firstOrNull { it.startsWith("model:") }
                    ?.substringAfter("model:")
                    ?.replace('_', ' ')
                    ?: udid

                Device(platform = "android", udid = udid, name = model)
            }
    }

    /**
     * Parse `xcrun xctrace list devices` output:
     * ```
     * == Devices ==
     * MyMac (UUID-WITH-DASHES)
     *
     * == Devices Offline ==
     * iPhone 15 (17.6.1) (00008120-00011DEE0105A01E)
     *
     * == Simulators ==
     * ...
     * ```
     *
     * Includes entries from both `== Devices ==` and `== Devices Offline ==`
     * (offline devices may be locked but still usable via maestro-runner).
     * Filters out Macs and simulators.
     */
    private fun discoverIos(): List<Device> {
        val output = exec(listOf("xcrun", "xctrace", "list", "devices"), timeoutSeconds = 10)
            ?: return emptyList()

        val lines = output.lines()
        val simulatorsStart = lines.indexOfFirst { it.trim() == "== Simulators ==" }
            .let { if (it < 0) lines.size else it }

        // Take everything before "== Simulators =="
        val deviceLines = lines.subList(0, simulatorsStart)
            .filter { line ->
                val trimmed = line.trim()
                trimmed.isNotEmpty() &&
                    !trimmed.startsWith("==") && // skip section headers
                    trimmed.contains("(") // must have parenthesized UDID
            }

        // Pattern: "iPhone 15 (17.6.1) (00008120-00011DEE0105A01E)" or "Name (UUID)"
        // UDID: 8+ hex chars with optional single dashes (NOT 8-4-4-4-12 UUID format)
        val udidPattern = Regex("\\(([0-9A-Fa-f][0-9A-Fa-f-]{7,})\\)\\s*$")

        return deviceLines.mapNotNull { line ->
            val match = udidPattern.find(line.trim()) ?: return@mapNotNull null
            val udid = match.groupValues[1]

            // Skip Macs — their UDIDs are standard UUIDs (8-4-4-4-12)
            if (Regex("^[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}$").matches(udid)) {
                return@mapNotNull null
            }

            // Name is everything before the last two parenthesized groups
            val name = line.substringBefore("(").trim()

            Device(platform = "ios", udid = udid, name = name)
        }
    }

    private fun exec(cmd: List<String>, timeoutSeconds: Long): String? {
        return try {
            val process = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText()
            val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                null
            } else if (process.exitValue() == 0) {
                output
            } else {
                null
            }
        } catch (_: Exception) {
            // Command not found (e.g. adb not installed, or xcrun on Linux)
            null
        }
    }
}
