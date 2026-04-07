package io.meshlink.e2e

import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import java.io.File

/**
 * Single-device tests run via maestro-runner on one physical device.
 *
 * Runs after [MultiDeviceMeshTest] to avoid interfering with BLE discovery.
 *
 * ## Lifecycle
 *
 * 1. **Device selection** — explicit UDID or auto-discovered
 * 2. **App installation** — installed once in `@BeforeAll`
 * 3. **Test execution** — each `@Test` runs a flow with `--no-app-install`
 *
 * Reuses the existing single-device Maestro flows from `maestro/flows/`.
 */
@Order(2)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class SingleDeviceMeshTest {

    private lateinit var device: MaestroRunner.DeviceSpec
    private lateinit var singleDeviceFlowsDir: File
    private lateinit var outputDir: File
    private var iosLogSession: DeviceLogger.LogSession? = null

    @BeforeAll
    fun setUp() {
        val explicitUdid = System.getProperty("deviceA.udid", "")
        val androidApp = System.getProperty("app.android", "")
        val iosApp = System.getProperty("app.ios", "")
        val teamId = System.getProperty("ios.teamId", "")

        val selected: DeviceDiscovery.Device

        if (explicitUdid.isNotBlank()) {
            val platform = System.getProperty("deviceA.platform", "android")
            selected = DeviceDiscovery.Device(platform, explicitUdid, explicitUdid)
        } else {
            val seed = System.getProperty("device.seed", "").toLongOrNull()
            val candidates = DeviceDiscovery.all()
            require(candidates.isNotEmpty()) {
                "No physical devices found. Connect an Android or iOS device."
            }

            val random = if (seed != null) kotlin.random.Random(seed) else kotlin.random.Random
            selected = candidates.random(random)
            println("🎲 Randomly selected device: $selected")
        }

        device = MaestroRunner.DeviceSpec(
            platform = selected.platform,
            udid = selected.udid,
            appFile = if (selected.platform == "ios") iosApp else androidApp,
            teamId = teamId
        )

        // Register device for cleanup on exit (including Ctrl-C)
        DeviceCleanup.track(device.platform, device.udid)

        // Locate single-device flows from maestro/ directory
        val rootFlowsDir = File(System.getProperty("flows.dir", "meshlink-e2e/flows"))
            .parentFile?.parentFile?.let { File(it, "maestro/flows") }
            ?: File("maestro/flows")
        singleDeviceFlowsDir = File(rootFlowsDir, if (selected.platform == "ios") "ios" else "android")
        require(singleDeviceFlowsDir.exists()) {
            "Single-device flows not found at: ${singleDeviceFlowsDir.absolutePath}"
        }

        outputDir = File(System.getProperty("output.dir", "build/reports/maestro"), "single-device")
        outputDir.mkdirs()

        // Start iOS log capture BEFORE WDA starts
        if (device.platform == "ios") {
            iosLogSession = DeviceLogger.start("ios", device.udid)
        }

        val flowsDirPath = System.getProperty("flows.dir", "meshlink-e2e/flows")
        val installFlow = File(flowsDirPath, "setup/install-app.yaml")
        require(installFlow.exists()) { "Install flow not found: ${installFlow.absolutePath}" }

        // iOS: build WDA + install app in one step (no-op flow, avoids launchApp race)
        if (device.platform == "ios") {
            val wdaFlow = File(flowsDirPath, "setup/setup-wda.yaml")
            require(wdaFlow.exists()) { "WDA setup flow not found: ${wdaFlow.absolutePath}" }
            val wdaResult = MaestroRunner.setupWda(
                device, wdaFlow, File(outputDir, "setup-wda")
            )
            require(wdaResult.passed) {
                "WDA setup + install failed on ${device.udid}, exit code ${wdaResult.exitCode}:\n" +
                    "STDOUT:\n${wdaResult.stdout}\nSTDERR:\n${wdaResult.stderr}"
            }
            println("✅ App installed on ${device.udid} (iOS + WDA)")
        } else {
            // Android: install app (UIA2 starts automatically)
            val result = MaestroRunner.installApp(
                device, installFlow, File(outputDir, "install")
            )
            require(result.passed) {
                "App installation failed on ${device.udid}, exit code ${result.exitCode}:\n" +
                    "STDOUT:\n${result.stdout}\nSTDERR:\n${result.stderr}"
            }
            println("✅ App installed on ${device.udid}")
        }
    }

    @Test
    @Order(1)
    @org.junit.jupiter.api.AfterAll
    fun dumpIosLogs() {
        iosLogSession?.let {
            DeviceLogger.stopAndPrint(it, "iOS logs", File(outputDir, "ios-log.txt"))
        }
    }

    fun appLaunchAndNavigation() = runFlow("01-app-launch-navigation.yaml", "01-navigation")

    @Test
    @Order(2)
    fun startAndStopMesh() = runFlow("02-start-stop-mesh.yaml", "02-lifecycle")

    @Test
    @Order(3)
    fun broadcastMessage() = runFlow("03-broadcast-message.yaml", "03-broadcast")

    @Test
    @Order(4)
    fun settingsPresets() = runFlow("04-settings-presets.yaml", "04-settings-presets")

    @Test
    @Order(5)
    fun settingsMtu() = runFlow("05-settings-mtu.yaml", "05-settings-mtu")

    @Test
    @Order(6)
    fun settingsMeshStatus() = runFlow("06-settings-mesh-status.yaml", "06-mesh-status")

    @Test
    @Order(7)
    fun diagnostics() = runFlow("07-diagnostics.yaml", "07-diagnostics")

    @Test
    @Order(8)
    fun meshVisualizer() = runFlow("08-mesh-visualizer.yaml", "08-mesh-visualizer")

    @Test
    @Order(9)
    fun healthCard() = runFlow("09-health-card.yaml", "09-health-card")

    private fun runFlow(flowName: String, outputName: String) {
        val flowFile = File(singleDeviceFlowsDir, flowName).also {
            require(it.exists()) { "Flow not found: ${it.absolutePath}" }
        }
        val result = MaestroRunner.run(device, flowFile, File(outputDir, outputName))
        assert(result.passed) {
            """
            |Flow FAILED (exit code ${result.exitCode})
            |STDOUT: ${result.stdout}
            |STDERR: ${result.stderr}
            """.trimMargin()
        }
    }
}
