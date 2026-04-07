package io.meshlink.e2e

import java.util.concurrent.TimeUnit

/**
 * Cleans up apps on devices when the test process exits (including Ctrl-C).
 *
 * Registers a JVM shutdown hook that force-stops the MeshLink sample app
 * on all tracked devices.
 *
 * - **Android**: `adb shell am force-stop`
 * - **iOS**: `xcrun devicectl` (find PID, then terminate)
 */
object DeviceCleanup {

    private const val APP_PACKAGE = "io.meshlink.sample"

    private val trackedDevices = mutableListOf<Pair<String, String>>() // (platform, udid)
    private var hookRegistered = false

    @Synchronized
    fun track(platform: String, udid: String) {
        if (trackedDevices.any { it.first == platform && it.second == udid }) return
        trackedDevices.add(platform to udid)
        if (!hookRegistered) {
            hookRegistered = true
            Runtime.getRuntime().addShutdownHook(Thread({
                cleanupAll()
            }, "device-cleanup"))
        }
    }

    private fun cleanupAll() {
        if (trackedDevices.isEmpty()) return
        System.err.println("\n🧹 Cleaning up apps on ${trackedDevices.size} device(s)...")
        for ((platform, udid) in trackedDevices.toList()) {
            try {
                forceStopApp(platform, udid)
            } catch (e: Exception) {
                System.err.println("   ✗ Failed to clean up $udid ($platform): ${e.message}")
            }
        }
    }

    fun forceStopApp(platform: String, udid: String) {
        when (platform) {
            "ios" -> forceStopIos(udid)
            else -> forceStopAndroid(udid)
        }
    }

    private fun forceStopAndroid(udid: String) {
        if (exec(listOf("adb", "-s", udid, "shell", "am", "force-stop", APP_PACKAGE))) {
            System.err.println("   ✓ Stopped $APP_PACKAGE on $udid (android)")
        }
    }

    private fun forceStopIos(udid: String) {
        val pids = findIosPids(udid, listOf("MeshLinkSample", "WebDriverAgentRunner"))
        for ((name, pid) in pids) {
            val success = exec(
                listOf(
                    "xcrun", "devicectl", "device", "process", "terminate",
                    "--device", udid,
                    "--pid", pid.toString()
                )
            )
            if (success) {
                System.err.println("   ✓ Terminated $name (pid $pid) on $udid")
            }
        }
    }

    /**
     * Find PIDs of processes matching any of the given executable names.
     * Returns a list of (name, pid) pairs.
     */
    private fun findIosPids(udid: String, names: List<String>): List<Pair<String, Int>> {
        val jsonFile = java.io.File.createTempFile("meshlink-proclist", ".json")
        try {
            val success = exec(
                listOf(
                    "xcrun", "devicectl", "device", "info", "processes",
                    "--device", udid,
                    "--json-output", jsonFile.absolutePath,
                    "--quiet"
                )
            )
            if (!success || !jsonFile.exists() || jsonFile.length() == 0L) return emptyList()

            val json = jsonFile.readText()
            val results = mutableListOf<Pair<String, Int>>()

            for (name in names) {
                val patterns = listOf(
                    Regex(
                        "\"processIdentifier\"\\s*:\\s*(\\d+)\\s*,\\s*" +
                            "\"executable\"\\s*:\\s*\"[^\"]*$name"
                    ),
                    Regex(
                        "\"executable\"\\s*:\\s*\"[^\"]*$name[^\"]*\"\\s*,\\s*" +
                            "\"processIdentifier\"\\s*:\\s*(\\d+)"
                    )
                )
                for (pattern in patterns) {
                    val match = pattern.find(json)
                    if (match != null) {
                        val pid = match.groupValues[1].toIntOrNull()
                            ?: match.groupValues[2].toIntOrNull()
                        if (pid != null) {
                            results.add(name to pid)
                            break
                        }
                    }
                }
            }
            return results
        } catch (_: Exception) {
            return emptyList()
        } finally {
            jsonFile.delete()
        }
    }

    private fun exec(cmd: List<String>): Boolean {
        return try {
            val process = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()
            // Drain output to prevent pipe buffer deadlock
            process.inputStream.bufferedReader().readText()
            val finished = process.waitFor(15, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                false
            } else {
                process.exitValue() == 0
            }
        } catch (_: Exception) {
            false
        }
    }
}
