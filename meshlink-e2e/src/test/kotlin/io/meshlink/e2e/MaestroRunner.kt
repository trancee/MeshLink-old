package io.meshlink.e2e

import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Runs `maestro-runner` flows on physical devices.
 *
 * Each invocation spawns a `maestro-runner` process targeting a specific
 * device UDID. For multi-device tests, two processes run concurrently —
 * BLE discovery naturally synchronizes them.
 *
 * ## App installation
 *
 * Apps are installed **once** via [installApp] before any flows run.
 * All subsequent [run] / [runPair] / [runSame] invocations pass
 * `--no-app-install` so the app is not reinstalled between tests.
 */
object MaestroRunner {

    data class DeviceSpec(
        val platform: String,
        val udid: String,
        val appFile: String,
        val teamId: String = ""
    )

    data class RunResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String
    ) {
        val passed: Boolean get() = exitCode == 0
    }

    private val binary: String
        get() = System.getProperty("maestro.runner", "maestro-runner")

    /**
     * Resolve MAESTRO_RUNNER_HOME — needed so maestro-runner can find its
     * bundled drivers (UIAutomator2 APKs, WDA, etc.).
     *
     * Resolution order:
     * 1. Env var MAESTRO_RUNNER_HOME (if already set)
     * 2. ~/.maestro-runner/bin (default install location)
     * 3. Sibling of the maestro-runner binary (e.g. /usr/local/bin/../)
     */
    private val runnerHome: String by lazy {
        // System property (from e2e-local.properties or -D flag)
        val sysProp = System.getProperty("maestro.runner.home", "")
        if (sysProp.isNotBlank() && File(sysProp, "drivers").isDirectory) return@lazy sysProp

        // Env var
        val env = System.getenv("MAESTRO_RUNNER_HOME") ?: ""
        if (env.isNotBlank() && File(env, "drivers").isDirectory) return@lazy env

        // Default install location
        val home = File(System.getProperty("user.home"), ".maestro-runner/bin")
        if (File(home, "drivers").isDirectory) return@lazy home.absolutePath

        // Fallback: resolve from binary path
        val binaryFile = findOnPath(binary)
        if (binaryFile != null) {
            val parent = binaryFile.parentFile
            if (parent != null && File(parent, "drivers").isDirectory) {
                return@lazy parent.absolutePath
            }
        }

        // Give up — let maestro-runner figure it out
        ""
    }

    private fun findOnPath(name: String): File? {
        // If it's an absolute path, use it directly
        val direct = File(name)
        if (direct.isAbsolute && direct.exists()) return direct.canonicalFile

        // Search PATH
        val pathDirs = System.getenv("PATH")?.split(File.pathSeparator) ?: return null
        return pathDirs.map { File(it, name) }.firstOrNull { it.exists() }?.canonicalFile
    }


    /**
     * Build WDA and install the app on an iOS device in one step.
     */
    fun setupWda(
        device: DeviceSpec,
        installFlow: File,
        outputDir: File,
        timeoutSeconds: Long = 600
    ): RunResult {
        if (device.platform != "ios") return RunResult(0, "", "")

        patchWdaBundleIdIfNeeded()

        println("🛠️ Building WDA and installing app on ${device.udid}...")

        val cmd = mutableListOf(
            binary,
            "--platform", "ios",
            "--device", device.udid
        )

        // Install the app binary if available
        if (device.appFile.isNotBlank() && File(device.appFile).exists()) {
            cmd += listOf("--app-file", device.appFile)
        }

        if (device.teamId.isNotBlank()) {
            cmd += listOf("--team-id", device.teamId)
        }

        cmd += listOf(
            "test",
            "--output", outputDir.absolutePath,
            "--flatten",
            installFlow.absolutePath
        )

        return execute(cmd, timeoutSeconds)
    }
    /**
     * Install the app on a device. Call once per device before running flows.
     * For iOS, [setupWda] must be called first.
     */
    fun installApp(device: DeviceSpec, noOpFlow: File, outputDir: File, timeoutSeconds: Long = 600): RunResult {
        if (device.appFile.isBlank() || !File(device.appFile).exists()) {
            println("⏭ Skipping install for ${device.udid} — no app file provided (assuming pre-installed)")
            return RunResult(0, "", "")
        }

        println("📲 Installing app on ${device.udid} (${device.platform})...")

        // Android: use adb install directly — avoids the overhead of starting
        // the UIAutomator2 server just to install an APK. The Play Protect
        // dialog is handled by the start-mesh-fresh.yaml subflow instead.
        if (device.platform == "android") {
            return adbInstall(device)
        }

        // iOS: run maestro-runner with the install flow to handle system alerts.
        // WDA was already built by setupWda() so skip driver install.
        val cmd = mutableListOf(
            binary,
            "--platform", device.platform,
            "--device", device.udid,
            "--app-file", device.appFile,
            "--no-driver-install"
        )

        if (device.teamId.isNotBlank()) {
            cmd += listOf("--team-id", device.teamId)
        }

        cmd += listOf(
            "test",
            "--output", outputDir.absolutePath,
            "--flatten",
            noOpFlow.absolutePath
        )

        return execute(cmd, timeoutSeconds)
    }

    /**
     * Install an APK on an Android device via `adb install`.
     * Much faster than going through maestro-runner because it skips
     * UIAutomator2 server startup.
     *
     * Disables Play Protect install-time verification first to prevent
     * the "Send app for security check?" dialog from blocking installation.
     */
    private fun adbInstall(device: DeviceSpec): RunResult {
        // Disable Play Protect install-time verification to avoid blocking dialog
        ProcessBuilder(
            listOf(
                "adb", "-s", device.udid, "shell", "settings", "put", "global",
                "package_verifier_user_consent", "-1"
            )
        ).start().waitFor(5, TimeUnit.SECONDS)

        val cmd = listOf("adb", "-s", device.udid, "install", "-r", "-g", device.appFile)
        println("→ ${cmd.joinToString(" ")}")
        val process = ProcessBuilder(cmd)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        val exited = process.waitFor(120, TimeUnit.SECONDS)
        val exitCode = if (exited) process.exitValue() else {
            process.destroyForcibly()
            -1
        }
        if (exitCode == 0) {
            println("✅ APK installed on ${device.udid}")
        } else {
            System.err.println("❌ adb install failed (exit $exitCode): $output")
        }
        return RunResult(exitCode, output, "")
    }

    /**
     * Install the app on two devices concurrently.
     */
    fun installApps(
        deviceA: DeviceSpec,
        deviceB: DeviceSpec,
        noOpFlow: File,
        outputDir: File,
        timeoutSeconds: Long = 600
    ): Pair<RunResult, RunResult> {
        val futureA = CompletableFuture.supplyAsync {
            installApp(deviceA, noOpFlow, File(outputDir, "install-A"), timeoutSeconds)
        }
        val futureB = CompletableFuture.supplyAsync {
            installApp(deviceB, noOpFlow, File(outputDir, "install-B"), timeoutSeconds)
        }

        val resultA = futureA.get(timeoutSeconds + 30, TimeUnit.SECONDS)
        val resultB = futureB.get(timeoutSeconds + 30, TimeUnit.SECONDS)

        return resultA to resultB
    }

    /**
     * Run a single flow on one device. Blocks until completion.
     * App is NOT installed — call [installApp] first.
     * Device logs are captured and printed if [captureLogs] is true.
     */
    fun run(
        device: DeviceSpec,
        flowFile: File,
        outputDir: File,
        timeoutSeconds: Long = 300,
        captureLogs: Boolean = true
    ): RunResult {
        // Only capture per-flow logs for Android.
        // iOS logs are captured at the suite level (started before WDA).
        val logSession = if (captureLogs && device.platform != "ios") {
            DeviceLogger.start(device.platform, device.udid)
        } else {
            null
        }

        val cmd = buildCommand(device, flowFile, outputDir)
        val result = execute(cmd, timeoutSeconds)

        if (logSession != null) {
            val label = flowFile.nameWithoutExtension
            DeviceLogger.stopAndPrint(
                logSession, label,
                saveToFile = File(outputDir, "device-log.txt")
            )
        }

        return result
    }

    /**
     * Run two flows concurrently on two devices. Returns when both complete.
     */
    fun runPair(
        deviceA: DeviceSpec,
        flowA: File,
        deviceB: DeviceSpec,
        flowB: File,
        outputDir: File,
        timeoutSeconds: Long = 300,
        captureLogs: Boolean = true
    ): Pair<RunResult, RunResult> {
        val outputA = File(outputDir, "deviceA")
        val outputB = File(outputDir, "deviceB")

        val logA = if (captureLogs && deviceA.platform != "ios") {
            DeviceLogger.start(deviceA.platform, deviceA.udid)
        } else {
            null
        }
        val logB = if (captureLogs && deviceB.platform != "ios") {
            DeviceLogger.start(deviceB.platform, deviceB.udid)
        } else {
            null
        }

        val futureA = CompletableFuture.supplyAsync {
            val cmd = buildCommand(deviceA, flowA, outputA)
            execute(cmd, timeoutSeconds)
        }
        val futureB = CompletableFuture.supplyAsync {
            val cmd = buildCommand(deviceB, flowB, outputB)
            execute(cmd, timeoutSeconds)
        }

        val resultA = futureA.get(timeoutSeconds + 30, TimeUnit.SECONDS)
        val resultB = futureB.get(timeoutSeconds + 30, TimeUnit.SECONDS)

        if (logA != null) {
            DeviceLogger.stopAndPrint(logA, "${flowA.nameWithoutExtension} [A]",
                saveToFile = File(outputA, "device-log.txt"))
        }
        if (logB != null) {
            DeviceLogger.stopAndPrint(logB, "${flowB.nameWithoutExtension} [B]",
                saveToFile = File(outputB, "device-log.txt"))
        }

        return resultA to resultB
    }

    /**
     * Run the same flow on two devices concurrently (symmetric scenario).
     */
    fun runSame(
        deviceA: DeviceSpec,
        deviceB: DeviceSpec,
        flow: File,
        outputDir: File,
        timeoutSeconds: Long = 300,
        captureLogs: Boolean = true
    ): Pair<RunResult, RunResult> = runPair(deviceA, flow, deviceB, flow, outputDir, timeoutSeconds, captureLogs)

    /**
     * Build a command for running a flow. Never includes `--app-file` —
     * always passes `--no-app-install` since installation is done separately
     * via [installApp]. Driver install (WDA/UIA2) is not skipped because
     * WDA needs to be started for each session even if already built.
     */
    private fun buildCommand(device: DeviceSpec, flowFile: File, outputDir: File): List<String> {
        val cmd = mutableListOf(
            binary,
            "--platform", device.platform,
            "--device", device.udid,
            "--no-app-install"
        )

        if (device.teamId.isNotBlank() && device.platform == "ios") {
            cmd += listOf("--team-id", device.teamId)
        }

        cmd += listOf(
            "test",
            "--output", outputDir.absolutePath,
            "--flatten",
            flowFile.absolutePath
        )

        return cmd
    }

    /** Active maestro-runner processes — killed on shutdown. */
    private val activeProcesses = java.util.concurrent.ConcurrentHashMap.newKeySet<Process>()

    init {
        Runtime.getRuntime().addShutdownHook(Thread({
            for (p in activeProcesses) {
                try {
                    // Kill the entire process tree. maestro-runner spawns
                    // child processes (xcodebuild, WDA) that survive SIGKILL
                    // on the parent alone.
                    val pid = p.pid()
                    // Kill children first, then parent
                    ProcessBuilder("pkill", "-9", "-P", pid.toString())
                        .start().waitFor(3, TimeUnit.SECONDS)
                    p.destroyForcibly()
                } catch (_: Exception) {
                    try { p.destroyForcibly() } catch (_: Exception) { }
                }
            }
        }, "maestro-runner-cleanup"))
    }

    private fun execute(cmd: List<String>, timeoutSeconds: Long): RunResult {
        println("   → ${cmd.joinToString(" ")}")
        val pb = ProcessBuilder(cmd)
            .redirectErrorStream(false)

        // Set MAESTRO_RUNNER_HOME so drivers can be found
        if (runnerHome.isNotBlank()) {
            pb.environment()["MAESTRO_RUNNER_HOME"] = runnerHome
        }

        val process = pb.start()
        activeProcesses.add(process)

        // Read stdout and stderr concurrently to avoid pipe buffer deadlocks
        val stdoutFuture = CompletableFuture.supplyAsync {
            process.inputStream.bufferedReader().readText()
        }
        val stderrFuture = CompletableFuture.supplyAsync {
            process.errorStream.bufferedReader().readText()
        }

        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            activeProcesses.remove(process)
            val stdout = try { stdoutFuture.get(5, TimeUnit.SECONDS) } catch (_: Exception) { "" }
            val stderr = try { stderrFuture.get(5, TimeUnit.SECONDS) } catch (_: Exception) { "" }
            return RunResult(-1, stdout, "Process timed out after ${timeoutSeconds}s\n$stderr")
        }

        activeProcesses.remove(process)

        val stdout = stdoutFuture.get(10, TimeUnit.SECONDS)
        val stderr = stderrFuture.get(10, TimeUnit.SECONDS)
        val filteredStderr = filterBuildNoise(stderr)

        println("   ← exit code ${process.exitValue()}")
        if (process.exitValue() != 0) {
            println("   STDOUT: ${stdout.take(2000)}")
            println("   STDERR: ${filteredStderr.take(2000)}")
        }

        return RunResult(process.exitValue(), stdout, filteredStderr)
    }

    // ── Output Filtering ─────────────────────────────────────

    /**
     * Remove noisy xcodebuild destination listings and other build noise
     * from stderr output.
     */
    private fun filterBuildNoise(stderr: String): String {
        return stderr.lines()
            .filter { line ->
                !line.trimStart().startsWith("{ platform:") &&
                    !line.contains("Using the first of multiple matching destinations") &&
                    !line.contains("IDERunDestination") &&
                    !line.contains("ExecuteExternalTool") &&
                    !line.contains("Build description signature") &&
                    !line.contains("Build description path")
            }
            .joinToString("\n")
    }

    // ── WDA Bundle ID Patching ───────────────────────────────────

    private val wdaPatched = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Patch the WDA Xcode project's bundle ID from `com.facebook.WebDriverAgentRunner`
     * to a custom value so it can be code-signed with your development team.
     *
     * Patches both:
     * - `$MAESTRO_RUNNER_HOME/drivers/ios/WebDriverAgent/` (home copy)
     * - `./drivers/ios/WebDriverAgent/` (local copy, if maestro-runner created it)
     */
    private fun patchWdaBundleIdIfNeeded() {
        if (!wdaPatched.compareAndSet(false, true)) return

        val customBundleId = System.getProperty("ios.wdaBundleId", "")
        if (customBundleId.isBlank()) {
            println("   ℹ️ No ios.wdaBundleId set — using default WDA bundle ID")
            println("   ℹ️ If WDA build fails, set ios.wdaBundleId in e2e-local.properties")
            return
        }

        val oldId = "com.facebook.WebDriverAgentRunner"
        println("   🔧 Patching WDA bundle ID: $oldId → $customBundleId")

        // Find all WDA project.pbxproj files to patch
        val candidates = mutableListOf<File>()

        // Home copy
        if (runnerHome.isNotBlank()) {
            candidates += File(runnerHome, "drivers/ios/WebDriverAgent/WebDriverAgent.xcodeproj/project.pbxproj")
        }

        // Local copy (maestro-runner may copy drivers/ into CWD)
        candidates += File("drivers/ios/WebDriverAgent/WebDriverAgent.xcodeproj/project.pbxproj")

        for (pbxproj in candidates) {
            if (!pbxproj.exists()) continue
            val content = pbxproj.readText()
            if (content.contains(oldId)) {
                pbxproj.writeText(content.replace(oldId, customBundleId))
                println("   ✓ Patched ${pbxproj.absolutePath}")
            }
        }
    }
}
