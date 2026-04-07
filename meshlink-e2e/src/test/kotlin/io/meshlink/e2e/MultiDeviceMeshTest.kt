package io.meshlink.e2e

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.ClassOrderer
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestClassOrder
import org.junit.jupiter.api.TestMethodOrder
import java.io.File

/**
 * Multi-device tests covering Gherkin scenarios that require two physical
 * devices communicating over real BLE.
 *
 * Each test runs a **pair** of maestro-runner flows concurrently — one per
 * device. BLE discovery naturally synchronizes them via `extendedWaitUntil`
 * in the YAML flows.
 *
 * ## Gherkin Scenarios Covered
 *
 * ### Peer Discovery (@discovery)
 * - Scenario: Peer found and lost events are emitted
 *
 * ### Direct Messaging (@messaging)
 * - Scenario: Plaintext direct message between two neighbors
 * - Scenario: Bidirectional messaging between two peers
 *
 * ### Broadcasting (@messaging @broadcast)
 * - Scenario: Broadcast reaches all neighbors
 *
 * ### Handshake Diagnostics (@diagnostics @handshake)
 * - Scenario: Handshake diagnostic events are emitted during key exchange
 *
 * ### Mesh Lifecycle (@lifecycle)
 * - Scenario: Mesh can be stopped and restarted with full functionality
 *
 * ### Encrypted Broadcast (@encryption @broadcast)
 * - Scenario: Encrypted broadcast flood (two-device subset)
 */
@Order(1)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class MultiDeviceMeshTest : MultiDeviceTestBase() {

    private fun requireBothDevices() {
        assumeTrue(bothDevicesReady) {
            "Both devices must be ready — one or more failed app installation"
        }
    }

    /**
     * Gherkin: Scenario: Peer found and lost events are emitted
     */
    @Test
    @Order(1)
    fun peerFoundAndLostEvents() {
        requireBothDevices()
        val (resultA, resultB) = MaestroRunner.runPair(
            deviceA, multiDeviceFlow("01-discovery-sender.yaml"),
            deviceB, multiDeviceFlow("01-discovery-receiver.yaml"),
            File(outputDir, "01-discovery"),
            timeoutSeconds = 120
        )
        assertPassed(resultA, "Discovery sender")
        assertPassed(resultB, "Discovery receiver")
    }

    /**
     * Gherkin: Scenario: Plaintext direct message between two neighbors
     */
    @Test
    @Order(2)
    fun plaintextDirectMessage() {
        requireBothDevices()
        val (resultA, resultB) = MaestroRunner.runPair(
            deviceA, multiDeviceFlow("02-direct-message-sender.yaml"),
            deviceB, multiDeviceFlow("02-direct-message-receiver.yaml"),
            File(outputDir, "02-direct-message"),
            timeoutSeconds = 180
        )
        assertPassed(resultA, "Direct message sender")
        assertPassed(resultB, "Direct message receiver")
    }

    /**
     * Gherkin: Scenario: Broadcast reaches all neighbors
     */
    @Test
    @Order(3)
    fun broadcastReachesNeighbor() {
        requireBothDevices()
        val (resultA, resultB) = MaestroRunner.runPair(
            deviceA, multiDeviceFlow("03-broadcast-sender.yaml"),
            deviceB, multiDeviceFlow("03-broadcast-receiver.yaml"),
            File(outputDir, "03-broadcast"),
            timeoutSeconds = 180
        )
        assertPassed(resultA, "Broadcast sender")
        assertPassed(resultB, "Broadcast receiver")
    }

    /**
     * Gherkin: Scenario: Bidirectional messaging between two peers
     */
    @Test
    @Order(4)
    fun bidirectionalMessaging() {
        requireBothDevices()
        val (resultA, resultB) = MaestroRunner.runPair(
            deviceA, multiDeviceFlow("04-bidirectional-a.yaml"),
            deviceB, multiDeviceFlow("04-bidirectional-b.yaml"),
            File(outputDir, "04-bidirectional"),
            timeoutSeconds = 180
        )
        assertPassed(resultA, "Bidirectional device A")
        assertPassed(resultB, "Bidirectional device B")
    }

    /**
     * Gherkin: Scenario: Handshake diagnostic events are emitted
     *
     * Both devices run the same flow — symmetric scenario.
     */
    @Test
    @Order(5)
    fun handshakeDiagnostics() {
        requireBothDevices()
        val (resultA, resultB) = MaestroRunner.runSame(
            deviceA, deviceB,
            multiDeviceFlow("05-handshake-diagnostics.yaml"),
            File(outputDir, "05-handshake-diagnostics"),
            timeoutSeconds = 180
        )
        assertPassed(resultA, "Handshake diagnostics device A")
        assertPassed(resultB, "Handshake diagnostics device B")
    }

    /**
     * Gherkin: Scenario: Mesh can be stopped and restarted with full functionality
     *
     * Known issue: After restart, stale GATT data from the previous session
     * interferes with the new handshake. The real step-2 is lost because old
     * GATT connections deliver stale encrypted data from the previous session.
     * Needs a deeper BLE transport fix (explicit GATT connection teardown on stop).
     */
    @Test
    @Order(6)
    @Disabled("Stale GATT data after restart causes handshake failure — #55")
    fun meshRestartWithRediscovery() {
        requireBothDevices()
        val (resultA, resultB) = MaestroRunner.runPair(
            deviceA, multiDeviceFlow("06-restart-sender.yaml"),
            deviceB, multiDeviceFlow("06-restart-receiver.yaml"),
            File(outputDir, "06-restart"),
            timeoutSeconds = 300
        )
        assertPassed(resultA, "Restart sender")
        assertPassed(resultB, "Restart receiver")
    }

    /**
     * Gherkin: Scenario: Encrypted broadcast flood (two-device subset)
     */
    @Test
    @Order(7)
    fun encryptedBroadcast() {
        requireBothDevices()
        val (resultA, resultB) = MaestroRunner.runPair(
            deviceA, multiDeviceFlow("07-encrypted-broadcast-sender.yaml"),
            deviceB, multiDeviceFlow("07-encrypted-broadcast-receiver.yaml"),
            File(outputDir, "07-encrypted-broadcast"),
            timeoutSeconds = 180
        )
        assertPassed(resultA, "Encrypted broadcast sender")
        assertPassed(resultB, "Encrypted broadcast receiver")
    }
}
