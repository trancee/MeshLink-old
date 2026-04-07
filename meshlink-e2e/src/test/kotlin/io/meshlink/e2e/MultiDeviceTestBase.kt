package io.meshlink.e2e

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import java.io.File

/**
 * Base class for multi-device maestro-runner tests.
 *
 * ## Lifecycle
 *
 * 1. **Device selection** — explicit UDIDs or auto-discovered
 * 2. **App installation** — both devices install the app concurrently, once
 * 3. **Test execution** — each `@Test` runs flows with `--no-app-install`
 *
 * ## Device selection (in priority order)
 *
 * 1. **Explicit UDIDs** via `-DdeviceA.udid=X -DdeviceB.udid=Y`
 * 2. **Auto-discovery** — scans connected devices with `adb devices` and
 *    `xcrun xctrace list devices`, then randomly picks two.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class MultiDeviceTestBase {

    protected lateinit var deviceA: MaestroRunner.DeviceSpec
    protected lateinit var deviceB: MaestroRunner.DeviceSpec
    protected var bothDevicesReady: Boolean = false
    protected lateinit var flowsDir: File
    protected lateinit var outputDir: File
    private var iosLogSessionA: DeviceLogger.LogSession? = null
    private var iosLogSessionB: DeviceLogger.LogSession? = null

    @BeforeAll
    fun setUpDevices() {
        val explicitA = System.getProperty("deviceA.udid", "")
        val explicitB = System.getProperty("deviceB.udid", "")

        val androidApp = System.getProperty("app.android", "")
        val iosApp = System.getProperty("app.ios", "")
        val teamId = System.getProperty("ios.teamId", "")

        if (explicitA.isNotBlank() && explicitB.isNotBlank()) {
            val platformA = System.getProperty("deviceA.platform", "android")
            val platformB = System.getProperty("deviceB.platform", "android")

            deviceA = MaestroRunner.DeviceSpec(
                platform = platformA,
                udid = explicitA,
                appFile = if (platformA == "ios") iosApp else androidApp,
                teamId = teamId
            )
            deviceB = MaestroRunner.DeviceSpec(
                platform = platformB,
                udid = explicitB,
                appFile = if (platformB == "ios") iosApp else androidApp,
                teamId = teamId
            )
        } else {
            val seed = System.getProperty("device.seed", "").toLongOrNull()
            val preferMixed = System.getProperty("device.preferMixed", "true")
                .toBooleanStrictOrNull() ?: true

            val selected = DeviceDiscovery.randomSelect(
                count = 2, seed = seed, preferMixed = preferMixed
            )

            println("🎲 Randomly selected devices for this run:")
            selected.forEachIndexed { i, d -> println("   Device ${('A' + i)}: $d") }

            deviceA = selected[0].toSpec(androidApp, iosApp, teamId)
            deviceB = selected[1].toSpec(androidApp, iosApp, teamId)
        }

        flowsDir = File(System.getProperty("flows.dir", "meshlink-e2e/flows"))
        outputDir = File(System.getProperty("output.dir", "build/reports/maestro"))
        outputDir.mkdirs()

        // Register devices for cleanup on exit (including Ctrl-C)
        DeviceCleanup.track(deviceA.platform, deviceA.udid)
        DeviceCleanup.track(deviceB.platform, deviceB.udid)

        // Start iOS log capture BEFORE WDA starts (WDA blocks idevicesyslog)
        if (deviceA.platform == "ios") {
            iosLogSessionA = DeviceLogger.start("ios", deviceA.udid)
        }
        if (deviceB.platform == "ios") {
            iosLogSessionB = DeviceLogger.start("ios", deviceB.udid)
        }

        // Install apps on both devices in parallel.
        // iOS: setupWda() builds WDA + installs app in one step.
        // Android: installApp() installs APK + runs install flow.
        val installFlow = File(flowsDir, "setup/install-app.yaml")
        require(installFlow.exists()) { "Install flow not found: ${installFlow.absolutePath}" }

        val wdaFlow = File(flowsDir, "setup/setup-wda.yaml")

        println("📲 Installing apps on both devices...")

        val futureA = java.util.concurrent.CompletableFuture.supplyAsync {
            if (deviceA.platform == "ios") {
                MaestroRunner.setupWda(deviceA, wdaFlow, File(outputDir, "setup-wda-A"))
            } else {
                MaestroRunner.installApp(deviceA, installFlow, File(outputDir, "install-A"))
            }
        }
        val futureB = java.util.concurrent.CompletableFuture.supplyAsync {
            if (deviceB.platform == "ios") {
                MaestroRunner.setupWda(deviceB, wdaFlow, File(outputDir, "setup-wda-B"))
            } else {
                MaestroRunner.installApp(deviceB, installFlow, File(outputDir, "install-B"))
            }
        }

        val resultA = futureA.get(630, java.util.concurrent.TimeUnit.SECONDS)
        val resultB = futureB.get(630, java.util.concurrent.TimeUnit.SECONDS)

        if (!resultA.passed) {
            printInstallFailure("A", deviceA, resultA)
        }
        if (!resultB.passed) {
            printInstallFailure("B", deviceB, resultB)
        }

        require(resultA.passed || resultB.passed) {
            "App installation failed on ALL devices. At least one device must succeed."
        }
        if (!resultA.passed) {
            println("⚠️ Device A install failed — multi-device tests will be skipped")
        }
        if (!resultB.passed) {
            println("⚠️ Device B install failed — multi-device tests will be skipped")
        }

        bothDevicesReady = resultA.passed && resultB.passed
        if (bothDevicesReady) {
            println("✅ App installed on both devices")
        }
    }

    @AfterAll
    fun dumpIosLogs() {
        iosLogSessionA?.let {
            DeviceLogger.stopAndPrint(it, "iOS logs [A]", File(outputDir, "ios-log-A.txt"))
        }
        iosLogSessionB?.let {
            DeviceLogger.stopAndPrint(it, "iOS logs [B]", File(outputDir, "ios-log-B.txt"))
        }
    }

    protected fun multiDeviceFlow(name: String): File =
        File(flowsDir, "multi-device/$name").also {
            require(it.exists()) { "Flow not found: ${it.absolutePath}" }
        }

    protected fun assertPassed(result: MaestroRunner.RunResult, label: String) {
        assert(result.passed) {
            """
            |$label FAILED (exit code ${result.exitCode})
            |
            |STDOUT:
            |${result.stdout}
            |
            |STDERR:
            |${result.stderr}
            """.trimMargin()
        }
    }

    private fun DeviceDiscovery.Device.toSpec(
        androidApp: String,
        iosApp: String,
        teamId: String
    ): MaestroRunner.DeviceSpec = MaestroRunner.DeviceSpec(
        platform = platform,
        udid = udid,
        appFile = if (platform == "ios") iosApp else androidApp,
        teamId = teamId
    )

    private fun printInstallFailure(label: String, device: MaestroRunner.DeviceSpec, result: MaestroRunner.RunResult) {
        val output = result.stdout + result.stderr
        System.err.println(
            "⚠️ App installation failed on device $label (${device.udid}), exit code ${result.exitCode}:\n" +
                "STDOUT:\n${result.stdout}\nSTDERR:\n${result.stderr}"
        )
        if (output.contains("certificate not trusted")) {
            System.err.println(
                "\n\uD83D\uDD11 FIX: Trust the developer certificate on the iOS device:\n" +
                    "   1. On the device: Settings → General → VPN & Device Management\n" +
                    "   2. Tap your Apple Development certificate → Trust\n" +
                    "   3. Re-run the tests\n"
            )
        }
        if (output.contains("WebDriverAgentRunner") && output.contains("Bundle Identifier")) {
            System.err.println(
                "\n\uD83D\uDD11 FIX: Set a custom WDA bundle ID in e2e-local.properties:\n" +
                    "   ios.wdaBundleId=io.meshlink.WebDriverAgentRunner\n"
            )
        }
    }
}
