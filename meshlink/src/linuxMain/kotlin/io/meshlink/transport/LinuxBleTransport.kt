@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.meshlink.transport

import bluetooth.*
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import platform.posix.SOCK_RAW
import platform.posix.SOCK_SEQPACKET
import platform.posix.bind
import platform.posix.close
import platform.posix.connect
import platform.posix.memset
import platform.posix.read
import platform.posix.setsockopt
import platform.posix.socket
import platform.posix.write
import kotlin.random.Random

/**
 * Result of a pre-flight BLE permission and capability check.
 *
 * @property allOk `true` if all required capabilities are present.
 * @property errors Fatal issues that prevent BLE from working.
 * @property warnings Non-fatal issues that may affect functionality.
 */
data class BlePermissionCheck(
    val allOk: Boolean,
    val errors: List<String>,
    val warnings: List<String>
)

/**
 * Linux BLE transport using raw HCI and L2CAP sockets.
 *
 * Communicates directly with the Linux kernel Bluetooth subsystem,
 * bypassing BlueZ/D-Bus. This provides:
 * - BLE scanning via HCI LE scan commands
 * - BLE advertising via HCI LE advertising commands
 * - GATT client via L2CAP ATT sockets
 *
 * **Requirements:**
 * - Linux kernel with Bluetooth support
 * - `CAP_NET_RAW` capability or root privileges
 * - BlueZ or equivalent must not hold exclusive HCI access
 *   (use `sudo hciconfig hci0 down && sudo hciconfig hci0 up` if needed)
 *
 * @param hciDeviceId HCI device index (default 0 = `hci0`)
 * @param scope Coroutine scope for background tasks
 */
class LinuxBleTransport(
    private val hciDeviceId: Int = 0,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
) : BleTransport {

    // ========================
    // Bluetooth adapter monitoring
    // ========================

    companion object {
        private const val TAG = "LinuxBle"
        private const val PEER_TIMEOUT_MS = 10_000L
        private const val PEER_SWEEP_INTERVAL_MS = 3_000L
        private const val ADAPTER_POLL_INTERVAL_MS = 2_000L
        private const val MGMT_HDR_SIZE = 6 // sizeof(mgmt_hdr): opcode(2) + index(2) + len(2)

        // LE scan parameters: 100ms interval, 50ms window (50% duty)
        private const val SCAN_INTERVAL: UShort = 0x00A0u // 100ms in 0.625ms units
        private const val SCAN_WINDOW: UShort = 0x0050u // 50ms

        // LE advertising parameters: 100ms interval
        private const val ADV_INTERVAL_MIN: UShort = 0x00A0u
        private const val ADV_INTERVAL_MAX: UShort = 0x00A0u

        // Hardcoded GATT handle removed — see #72.
        // Handles are now discovered dynamically via AttServiceDiscovery.
    }

    // -- Local peer ID --

    override val localPeerId: ByteArray = generatePeerId()

    override var advertisementServiceData: ByteArray = ByteArray(0)

    // -- HCI socket --

    private var hciSocket: Int = -1

    // -- Adapter state --

    private val _adapterEnabled = MutableStateFlow(false)

    /** Observable adapter state: `true` when hci device is UP and BLE is active. */
    val adapterEnabled: StateFlow<Boolean> = _adapterEnabled.asStateFlow()

    // -- Event flows --

    private val _advertisementEvents = MutableSharedFlow<AdvertisementEvent>(extraBufferCapacity = 64)
    override val advertisementEvents: Flow<AdvertisementEvent> = _advertisementEvents.asSharedFlow()

    private val _peerLostEvents = MutableSharedFlow<PeerLostEvent>(extraBufferCapacity = 64)
    override val peerLostEvents: Flow<PeerLostEvent> = _peerLostEvents.asSharedFlow()

    private val _incomingData = MutableSharedFlow<IncomingData>(extraBufferCapacity = 64)
    override val incomingData: Flow<IncomingData> = _incomingData.asSharedFlow()

    // -- Background jobs --

    private var scanJob: Job? = null
    private var peerSweepJob: Job? = null
    private var adapterMonitorJob: Job? = null
    private var mgmtSocket: Int = -1
    private var bleRequested = false // true between start and stop

    // -- Peer tracking --

    private data class TrackedPeer(
        val peerId: ByteArray,
        val bdaddr: ByteArray,
        val bdaddrType: UByte,
        var lastSeenMillis: Long,
        var advertisementPayload: ByteArray,
    )

    private val knownPeers = mutableMapOf<String, TrackedPeer>() // bdaddr hex → peer

    // -- L2CAP connections with discovered GATT handles --

    private data class GattConnection(
        val fd: Int,
        val dataWriteHandle: UShort,
    )

    private val gattConnections = mutableMapOf<String, GattConnection?>() // peerId hex → connection

    // ========================
    // BleTransport interface
    // ========================

    override suspend fun startAdvertisingAndScanning() = withContext(Dispatchers.IO) {
        log("Starting BLE on hci$hciDeviceId")
        bleRequested = true

        // Start the adapter monitor if not already running.
        // It persists across start/stop cycles.
        startAdapterMonitoring()

        if (!isBluetoothAvailable()) {
            log("Bluetooth adapter hci$hciDeviceId is not available or not enabled")
            return@withContext
        }

        startBle()
    }

    override suspend fun stopAll() = withContext(Dispatchers.IO) {
        log("Stopping all BLE activity")
        bleRequested = false
        tearDownBle()
    }

    /**
     * Check whether the process has the necessary permissions and capabilities
     * to use BLE. Returns a [BlePermissionCheck] with errors (fatal) and
     * warnings (non-fatal).
     *
     * Checks:
     * - Can open a raw HCI socket (`CAP_NET_RAW` or root)
     * - HCI adapter exists
     * - HCI adapter is UP
     */
    fun checkPermissions(): BlePermissionCheck {
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        val fd = socket(AF_BLUETOOTH, SOCK_RAW, BTPROTO_HCI)
        if (fd < 0) {
            errors.add(
                "Cannot open raw HCI socket — missing CAP_NET_RAW capability. " +
                    "Grant with: sudo setcap 'cap_net_raw,cap_net_admin+eip' <binary>"
            )
            return BlePermissionCheck(allOk = false, errors = errors, warnings = warnings)
        }

        val adapterUp = memScoped { isAdapterUp(fd) }
        close(fd)

        if (!adapterUp) {
            warnings.add(
                "hci$hciDeviceId is DOWN — will attempt to bring it up on start. " +
                    "If that fails, try: sudo hciconfig hci$hciDeviceId up"
            )
        }

        return BlePermissionCheck(allOk = errors.isEmpty(), errors = errors, warnings = warnings)
    }

    /**
     * Start monitoring the HCI adapter state independently of [startAdvertisingAndScanning].
     * Call once at app startup so [adapterEnabled] reflects the adapter state
     * even before the mesh is started. Safe to call multiple times.
     */
    fun startAdapterMonitoring() {
        if (adapterMonitorJob != null) return
        adapterMonitorJob = scope.launch(Dispatchers.IO) { adapterMonitorLoop() }
    }

    /**
     * Stop the adapter monitor. Call during app shutdown.
     */
    fun stopAdapterMonitoring() {
        adapterMonitorJob?.cancel()
        adapterMonitorJob = null
        closeMgmtSocket()
    }

    override suspend fun sendToPeer(peerId: ByteArray, data: ByteArray) = withContext(Dispatchers.IO) {
        val peerHex = peerId.toHexString()
        val peer = knownPeers.values.firstOrNull { it.peerId.toHexString() == peerHex }
        if (peer == null) {
            log("No known peer $peerHex")
            return@withContext
        }

        val conn = gattConnections.getOrPut(peerHex) {
            connectAndDiscover(peer.bdaddr, peer.bdaddrType)
        }
        if (conn == null) {
            log("GATT discovery failed for $peerHex")
            gattConnections.remove(peerHex)
            return@withContext
        }

        // Send as ATT Write Command (no response needed)
        val handle = conn.dataWriteHandle
        val attPdu = ByteArray(3 + data.size)
        attPdu[0] = ATT_OP_WRITE_CMD.toByte()
        attPdu[1] = (handle.toInt() and 0xFF).toByte()
        attPdu[2] = (handle.toInt() shr 8).toByte()
        data.copyInto(attPdu, 3)

        attPdu.usePinned { pinned ->
            val written = write(conn.fd, pinned.addressOf(0), attPdu.size.toULong())
            if (written < 0) {
                log("ATT write failed for $peerHex")
                close(conn.fd)
                gattConnections.remove(peerHex)
            }
        }
    }

    // ========================
    // Bluetooth availability check
    // ========================

    /**
     * Check whether the HCI adapter exists and is UP before opening
     * a raw socket. Uses the HCIGETDEVINFO ioctl to read device flags.
     *
     * If the adapter exists but is DOWN, attempts to bring it up via
     * HCIDEVUP (requires CAP_NET_ADMIN or root).
     *
     * @return `true` if the adapter is available and UP.
     */
    private fun isBluetoothAvailable(): Boolean = memScoped {
        val ctlSocket = socket(AF_BLUETOOTH, SOCK_RAW, BTPROTO_HCI)
        if (ctlSocket < 0) {
            log("Cannot open HCI control socket — Bluetooth may not be supported on this kernel")
            return false
        }

        val up = isAdapterUp(ctlSocket)
        if (!up) {
            log("hci$hciDeviceId is DOWN — attempting to bring it up...")
            val upResult = platform.posix.ioctl(ctlSocket, HCIDEVUP, hciDeviceId)
            if (upResult < 0) {
                log(
                    "Failed to bring up hci$hciDeviceId (errno=${platform.posix.errno}). " +
                        "Try: sudo hciconfig hci$hciDeviceId up"
                )
                close(ctlSocket)
                return false
            }
            log("hci$hciDeviceId brought UP successfully")
        } else {
            log("hci$hciDeviceId is UP and available")
        }

        close(ctlSocket)
        true
    }

    /**
     * Query the HCI_UP flag for hci[hciDeviceId] via an existing socket.
     *
     * @return `true` if the adapter is UP, `false` if DOWN or the ioctl fails.
     */
    private fun isAdapterUp(fd: Int): Boolean = memScoped {
        val devInfo = alloc<hci_dev_info>()
        memset(devInfo.ptr, 0, sizeOf<hci_dev_info>().toULong())
        devInfo.dev_id = hciDeviceId.toUShort()

        val result = platform.posix.ioctl(fd, HCIGETDEVINFO, devInfo.ptr)
        if (result < 0) return false

        (devInfo.flags.toInt() and (1 shl HCI_UP)) != 0
    }

    /**
     * Listen for adapter state changes via the Linux Bluetooth Management
     * API (mgmt). This is event-driven — no polling.
     *
     * Opens an `HCI_CHANNEL_CONTROL` socket bound to `HCI_DEV_NONE` and
     * blocks on `read()`. The kernel delivers events when any adapter
     * changes state:
     * - `MGMT_EV_INDEX_REMOVED` — adapter physically removed
     * - `MGMT_EV_INDEX_ADDED` — adapter (re)appeared
     * - `MGMT_EV_NEW_SETTINGS` — settings changed (powered off/on)
     *
     * When the adapter loses power or is removed, tears down BLE and
     * emits [PeerLostEvent] for all peers. When the adapter comes back,
     * automatically restarts scanning and advertising.
     *
     * Falls back to polling if the mgmt socket cannot be opened
     * (e.g. insufficient privileges).
     */
    private suspend fun adapterMonitorLoop() {
        mgmtSocket = openMgmtSocket()
        if (mgmtSocket < 0) {
            log("Cannot open mgmt socket — falling back to polling adapter state")
            adapterMonitorPollFallback()
            return
        }

        log("Monitoring adapter state via mgmt events")
        val buf = ByteArray(MGMT_HDR_SIZE + 256)
        var bleActive = hciSocket >= 0 // track actual BLE state

        // Set initial adapter state
        _adapterEnabled.value = memScoped {
            val probe = socket(AF_BLUETOOTH, SOCK_RAW, BTPROTO_HCI)
            if (probe < 0) {
                false
            } else {
                val up = isAdapterUp(probe)
                close(probe)
                up
            }
        }

        while (scope.isActive && mgmtSocket >= 0) {
            val bytesRead = buf.usePinned { pinned ->
                read(mgmtSocket, pinned.addressOf(0), buf.size.toULong())
            }
            if (bytesRead < MGMT_HDR_SIZE) continue

            val opcode = (buf[0].toInt() and 0xFF) or ((buf[1].toInt() and 0xFF) shl 8)
            val index = (buf[2].toInt() and 0xFF) or ((buf[3].toInt() and 0xFF) shl 8)

            // Only react to events for our adapter
            if (index != hciDeviceId) continue

            when (opcode) {
                MGMT_EV_INDEX_REMOVED -> {
                    _adapterEnabled.value = false
                    if (bleActive) {
                        log("hci$hciDeviceId removed — tearing down BLE")
                        emitLostEventsForAllPeers()
                        tearDownBle()
                        bleActive = false
                    }
                }
                MGMT_EV_INDEX_ADDED -> {
                    _adapterEnabled.value = true
                    if (!bleActive) {
                        log("hci$hciDeviceId re-added")
                        restartBle()
                        bleActive = hciSocket >= 0
                    }
                }
                MGMT_EV_NEW_SETTINGS -> {
                    if (bytesRead >= MGMT_HDR_SIZE + 4) {
                        val settings = (buf[6].toInt() and 0xFF) or
                            ((buf[7].toInt() and 0xFF) shl 8) or
                            ((buf[8].toInt() and 0xFF) shl 16) or
                            ((buf[9].toInt() and 0xFF) shl 24)
                        val powered = (settings and MGMT_SETTING_POWERED) != 0
                        _adapterEnabled.value = powered
                        if (!powered && bleActive) {
                            log("hci$hciDeviceId powered off — tearing down BLE")
                            emitLostEventsForAllPeers()
                            tearDownBle()
                            bleActive = false
                        } else if (powered && !bleActive) {
                            log("hci$hciDeviceId powered on")
                            restartBle()
                            bleActive = hciSocket >= 0
                        }
                    }
                }
            }
        }

        closeMgmtSocket()
    }

    /**
     * Open an HCI management socket for receiving adapter state events.
     * Binds to HCI_DEV_NONE on HCI_CHANNEL_CONTROL.
     */
    private fun openMgmtSocket(): Int = memScoped {
        val fd = socket(AF_BLUETOOTH, SOCK_RAW, BTPROTO_HCI)
        if (fd < 0) return -1

        val addr = alloc<sockaddr_hci>()
        memset(addr.ptr, 0, sizeOf<sockaddr_hci>().toULong())
        addr.hci_family = AF_BLUETOOTH.toUShort()
        addr.hci_dev = HCI_DEV_NONE.toUShort()
        addr.hci_channel = HCI_CHANNEL_CONTROL.toUShort()

        val result = bind(fd, addr.ptr.reinterpret(), sizeOf<sockaddr_hci>().toUInt())
        if (result < 0) {
            close(fd)
            return -1
        }
        fd
    }

    private fun closeMgmtSocket() {
        if (mgmtSocket >= 0) {
            close(mgmtSocket)
            mgmtSocket = -1
        }
    }

    /**
     * Fallback: poll adapter state when the mgmt socket is unavailable.
     * Handles both power-off (teardown) and power-on (restart).
     */
    private suspend fun adapterMonitorPollFallback() {
        var bleActive = hciSocket >= 0

        // Set initial adapter state
        _adapterEnabled.value = memScoped {
            val probe = socket(AF_BLUETOOTH, SOCK_RAW, BTPROTO_HCI)
            if (probe < 0) {
                false
            } else {
                val up = isAdapterUp(probe)
                close(probe)
                up
            }
        }

        while (scope.isActive) {
            delay(ADAPTER_POLL_INTERVAL_MS)
            val isUp = memScoped {
                val probe = socket(AF_BLUETOOTH, SOCK_RAW, BTPROTO_HCI)
                if (probe < 0) {
                    false
                } else {
                    val up = isAdapterUp(probe)
                    close(probe)
                    up
                }
            }
            if (!isUp && bleActive) {
                _adapterEnabled.value = false
                log("hci$hciDeviceId went DOWN — tearing down BLE activity")
                emitLostEventsForAllPeers()
                tearDownBle()
                bleActive = false
            } else if (isUp && !bleActive) {
                _adapterEnabled.value = true
                log("hci$hciDeviceId is back UP")
                restartBle()
                bleActive = hciSocket >= 0
            }
        }
    }

    /**
     * Emit [PeerLostEvent] for every currently tracked peer so the upper
     * layer treats them as disconnected.
     */
    private fun emitLostEventsForAllPeers() {
        for ((_, peer) in knownPeers) {
            _peerLostEvents.tryEmit(PeerLostEvent(peer.peerId))
        }
    }

    /**
     * Close the HCI socket, all GATT connections, and clear peer state.
     * Called from the adapter monitor when Bluetooth goes down, and
     * also reused by [stopAll].
     */
    private fun tearDownBle() {
        scanJob?.cancel()
        scanJob = null
        peerSweepJob?.cancel()
        peerSweepJob = null
        // Don't cancel adapterMonitorJob here — it calls this method
        // and will return after teardown.

        if (hciSocket >= 0) {
            stopLeScanning()
            stopLeAdvertising()
            close(hciSocket)
            hciSocket = -1
        }

        for ((_, conn) in gattConnections) {
            if (conn != null) close(conn.fd)
        }
        gattConnections.clear()
        knownPeers.clear()
    }

    /**
     * Re-open the HCI socket and restart scanning, advertising, and
     * background jobs after the adapter comes back online.
     */
    private fun restartBle() {
        if (!bleRequested) return
        startBle()
    }

    /**
     * Open the HCI socket, configure it, and launch scan/sweep jobs.
     * Shared by [startAdvertisingAndScanning] and [restartBle].
     */
    private fun startBle() {
        hciSocket = openHciSocket()
        if (hciSocket < 0) {
            log("Failed to open HCI socket")
            return
        }

        configureHciFilter()
        startLeAdvertising()
        startLeScanning()

        scanJob = scope.launch(Dispatchers.IO) { scanLoop() }
        peerSweepJob = scope.launch { peerSweepLoop() }
        _adapterEnabled.value = true
        log("BLE active")
    }

    // ========================
    // HCI socket management
    // ========================

    private fun openHciSocket(): Int = memScoped {
        val fd = socket(AF_BLUETOOTH, SOCK_RAW, BTPROTO_HCI)
        if (fd < 0) return fd

        val addr = alloc<sockaddr_hci>()
        memset(addr.ptr, 0, sizeOf<sockaddr_hci>().toULong())
        addr.hci_family = AF_BLUETOOTH.toUShort()
        addr.hci_dev = hciDeviceId.toUShort()
        addr.hci_channel = 0u

        val result = bind(fd, addr.ptr.reinterpret(), sizeOf<sockaddr_hci>().toUInt())
        if (result < 0) {
            close(fd)
            return -1
        }

        fd
    }

    private fun configureHciFilter() = memScoped {
        // Set all filter bits via raw bytes instead of struct fields —
        // cinterop maps C arrays as CArrayPointer, not Kotlin arrays.
        val filterBytes = ByteArray(sizeOf<hci_filter>().toInt())
        // type_mask at offset 0: accept HCI_EVENT_PKT (bit 4)
        filterBytes[0] = (1 shl HCI_EVENT_PKT).toByte()
        // event_mask at offset 4: accept all events
        for (i in 4..11) filterBytes[i] = 0xFF.toByte()

        filterBytes.usePinned { pinned ->
            setsockopt(
                hciSocket,
                SOL_HCI,
                HCI_FILTER,
                pinned.addressOf(0),
                filterBytes.size.toUInt(),
            )
        }
    }

    // ========================
    // LE scanning
    // ========================

    private fun startLeScanning() = memScoped {
        // Set scan parameters: active scan, 100ms interval, 50ms window
        val scanParams = alloc<hci_le_set_scan_parameters_cp>()
        scanParams.type = 0x01u // active scan
        scanParams.interval = SCAN_INTERVAL
        scanParams.window = SCAN_WINDOW
        scanParams.own_bdaddr_type = 0x00u
        scanParams.filter = 0x00u

        bt_hci_send_cmd(
            hciSocket,
            hci_opcode(OGF_LE_CTL.toUByte(), OCF_LE_SET_SCAN_PARAMETERS.toUShort()),
            sizeOf<hci_le_set_scan_parameters_cp>().toUByte(),
            scanParams.ptr,
        )

        // Enable scanning
        val scanEnable = alloc<hci_le_set_scan_enable_cp>()
        scanEnable.enable = 0x01u
        scanEnable.filter_dup = 0x00u // don't filter duplicates

        bt_hci_send_cmd(
            hciSocket,
            hci_opcode(OGF_LE_CTL.toUByte(), OCF_LE_SET_SCAN_ENABLE.toUShort()),
            sizeOf<hci_le_set_scan_enable_cp>().toUByte(),
            scanEnable.ptr,
        )

        log("LE scanning started")
    }

    private fun stopLeScanning() = memScoped {
        val scanEnable = alloc<hci_le_set_scan_enable_cp>()
        scanEnable.enable = 0x00u
        scanEnable.filter_dup = 0x00u

        bt_hci_send_cmd(
            hciSocket,
            hci_opcode(OGF_LE_CTL.toUByte(), OCF_LE_SET_SCAN_ENABLE.toUShort()),
            sizeOf<hci_le_set_scan_enable_cp>().toUByte(),
            scanEnable.ptr,
        )
    }

    // ========================
    // LE advertising
    // ========================

    private fun startLeAdvertising() = memScoped {
        // Set advertising parameters
        val advParams = alloc<hci_le_set_adv_parameters_cp>()
        advParams.min_interval = ADV_INTERVAL_MIN
        advParams.max_interval = ADV_INTERVAL_MAX
        advParams.type = 0x00u // ADV_IND (connectable undirected)
        advParams.own_bdaddr_type = 0x00u
        advParams.chan_map = 0x07u // all 3 channels
        advParams.filter = 0x00u

        bt_hci_send_cmd(
            hciSocket,
            hci_opcode(OGF_LE_CTL.toUByte(), OCF_LE_SET_ADVERTISING_PARAMETERS.toUShort()),
            sizeOf<hci_le_set_adv_parameters_cp>().toUByte(),
            advParams.ptr,
        )

        // Set advertising data: flags + MeshLink advertisement UUID.
        // Must use ADVERTISEMENT_UUID (the 32-bit Bluetooth Base UUID form)
        // to match Android's BLE scanner hardware filters.
        val advUuidBytes = uuidToLittleEndianBytes(GattConstants.ADVERTISEMENT_UUID)

        // AD structure: Flags (3B) + 128-bit Service UUID (18B) = 21B
        // If we have a 16-byte payload, encode it as a second 128-bit UUID
        // (matching Android's payloadToUuid encoding): + 18B = 39B total,
        // which exceeds a single 31B ad packet. Split across ad + scan rsp.
        val advBytes = ByteArray(32) // 1 byte length + 31 bytes data
        var pos = 1 // skip length byte at [0]
        advBytes[pos++] = 0x02 // AD length
        advBytes[pos++] = 0x01 // AD type: Flags
        advBytes[pos++] = 0x06 // LE General Discoverable + BR/EDR Not Supported

        // Primary ad packet: advertisement UUID only
        advBytes[pos++] = 0x11 // AD length (17 = 1 type + 16 UUID)
        advBytes[pos++] = 0x07 // AD type: Complete List of 128-bit Service UUIDs
        for (b in advUuidBytes) {
            advBytes[pos++] = b
        }
        advBytes[0] = (pos - 1).toByte() // total data length

        advBytes.usePinned { pinned ->
            bt_hci_send_cmd(
                hciSocket,
                hci_opcode(OGF_LE_CTL.toUByte(), OCF_LE_SET_ADVERTISING_DATA.toUShort()),
                sizeOf<hci_le_set_adv_data_cp>().toUByte(),
                pinned.addressOf(0),
            )
        }

        // Scan response: payload encoded as a second 128-bit service UUID
        // (same encoding Android uses via GattConstants.payloadToUuid).
        if (advertisementServiceData.size == 16) {
            val payloadUuidStr = GattConstants.payloadToUuid(advertisementServiceData)
            val payloadUuidBytes = uuidToLittleEndianBytes(payloadUuidStr)

            val scanRspBytes = ByteArray(32)
            var spos = 1
            scanRspBytes[spos++] = 0x11 // AD length (17 = 1 type + 16 UUID)
            scanRspBytes[spos++] = 0x07 // AD type: Complete List of 128-bit Service UUIDs
            for (b in payloadUuidBytes) {
                scanRspBytes[spos++] = b
            }
            scanRspBytes[0] = (spos - 1).toByte()

            scanRspBytes.usePinned { pinned ->
                bt_hci_send_cmd(
                    hciSocket,
                    hci_opcode(OGF_LE_CTL.toUByte(), OCF_LE_SET_SCAN_RSP_DATA.toUShort()),
                    sizeOf<hci_le_set_scan_rsp_data_cp>().toUByte(),
                    pinned.addressOf(0),
                )
            }
        }

        // Enable advertising
        val advEnable = alloc<hci_le_set_advertise_enable_cp>()
        advEnable.enable = 0x01u

        bt_hci_send_cmd(
            hciSocket,
            hci_opcode(OGF_LE_CTL.toUByte(), OCF_LE_SET_ADVERTISE_ENABLE.toUShort()),
            sizeOf<hci_le_set_advertise_enable_cp>().toUByte(),
            advEnable.ptr,
        )

        log("LE advertising started")
    }

    private fun stopLeAdvertising() = memScoped {
        val advEnable = alloc<hci_le_set_advertise_enable_cp>()
        advEnable.enable = 0x00u

        bt_hci_send_cmd(
            hciSocket,
            hci_opcode(OGF_LE_CTL.toUByte(), OCF_LE_SET_ADVERTISE_ENABLE.toUShort()),
            sizeOf<hci_le_set_advertise_enable_cp>().toUByte(),
            advEnable.ptr,
        )
    }

    // ========================
    // HCI event processing
    // ========================

    private fun scanLoop() {
        val buf = ByteArray(HCI_MAX_EVENT_SIZE + 1) // +1 for packet type byte
        while (scope.isActive && hciSocket >= 0) {
            val bytesRead = buf.usePinned { pinned ->
                read(hciSocket, pinned.addressOf(0), buf.size.toULong())
            }
            if (bytesRead <= 0) continue

            // buf[0] = packet type indicator (should be HCI_EVENT_PKT = 0x04)
            if (buf[0] != HCI_EVENT_PKT.toByte()) continue

            // buf[1] = event code, buf[2] = parameter length
            val eventCode = buf[1].toInt() and 0xFF
            if (eventCode != EVT_LE_META_EVENT) continue

            // buf[3] = LE sub-event code
            val subEvent = buf[3].toInt() and 0xFF
            if (subEvent != EVT_LE_ADVERTISING_REPORT) continue

            processAdvertisingReport(buf, bytesRead.toInt())
        }
    }

    private fun processAdvertisingReport(buf: ByteArray, length: Int) {
        // buf[4] = num reports
        val numReports = buf[4].toInt() and 0xFF
        var offset = 5

        for (i in 0 until numReports) {
            if (offset + 9 >= length) break

            // evtType at buf[offset] — not used, skip past it
            val bdaddrType = buf[offset + 1].toUByte()
            val bdaddr = buf.copyOfRange(offset + 2, offset + 8)
            val dataLen = buf[offset + 8].toInt() and 0xFF

            if (offset + 9 + dataLen >= length) break
            val advPayload = buf.copyOfRange(offset + 9, offset + 9 + dataLen)
            // rssi at buf[offset + 9 + dataLen] — not used

            offset += 10 + dataLen

            // Check if the advertisement contains the MeshLink advertisement UUID
            if (!containsMeshLinkAdvertisementUuid(advPayload)) continue

            // Extract the 16-byte payload from the second service UUID
            val extractedPayload = extractPayloadFromServiceUuids(advPayload) ?: advPayload

            val bdaddrHex = bdaddr.reversed().toByteArray().toHexString()
            val now = io.meshlink.util.currentTimeMillis()

            val peerId = derivePeerIdFromBdaddr(bdaddr)

            val existing = knownPeers[bdaddrHex]
            if (existing != null) {
                existing.lastSeenMillis = now
                existing.advertisementPayload = extractedPayload
            } else {
                knownPeers[bdaddrHex] = TrackedPeer(
                    peerId = peerId,
                    bdaddr = bdaddr,
                    bdaddrType = bdaddrType,
                    lastSeenMillis = now,
                    advertisementPayload = extractedPayload,
                )
            }

            _advertisementEvents.tryEmit(
                AdvertisementEvent(
                    peerId = peerId,
                    advertisementPayload = extractedPayload,
                ),
            )
        }
    }

    /** Check if an AD payload contains the MeshLink advertisement UUID. */
    private fun containsMeshLinkAdvertisementUuid(payload: ByteArray): Boolean {
        val targetUuid = uuidToLittleEndianBytes(GattConstants.ADVERTISEMENT_UUID)

        var pos = 0
        while (pos < payload.size - 1) {
            val adLen = payload[pos].toInt() and 0xFF
            if (adLen == 0 || pos + adLen >= payload.size) break
            val adType = payload[pos + 1].toInt() and 0xFF

            // 0x07 = Complete List of 128-bit Service UUIDs
            // 0x06 = Incomplete List of 128-bit Service UUIDs
            if (adType == 0x07 || adType == 0x06) {
                val uuidData = payload.copyOfRange(pos + 2, pos + 1 + adLen)
                // Check each 16-byte UUID in the list
                for (j in 0..uuidData.size - 16 step 16) {
                    if (uuidData.copyOfRange(j, j + 16).contentEquals(targetUuid)) {
                        return true
                    }
                }
            }
            pos += 1 + adLen
        }
        return false
    }

    /**
     * Extract the 16-byte advertisement payload from an AD structure.
     *
     * Android encodes the payload as a second 128-bit service UUID via
     * [GattConstants.payloadToUuid]. This method finds the first 128-bit
     * service UUID that is NOT the advertisement UUID and decodes it
     * back to the 16-byte payload.
     */
    private fun extractPayloadFromServiceUuids(payload: ByteArray): ByteArray? {
        val advUuid = uuidToLittleEndianBytes(GattConstants.ADVERTISEMENT_UUID)

        var pos = 0
        while (pos < payload.size - 1) {
            val adLen = payload[pos].toInt() and 0xFF
            if (adLen == 0 || pos + adLen >= payload.size) break
            val adType = payload[pos + 1].toInt() and 0xFF

            if (adType == 0x07 || adType == 0x06) {
                val uuidData = payload.copyOfRange(pos + 2, pos + 1 + adLen)
                for (j in 0..uuidData.size - 16 step 16) {
                    val uuid = uuidData.copyOfRange(j, j + 16)
                    if (!uuid.contentEquals(advUuid)) {
                        // Convert from little-endian BLE wire format to big-endian UUID string,
                        // then decode via GattConstants.uuidToPayload.
                        val uuidStr = littleEndianBytesToUuid(uuid)
                        return GattConstants.uuidToPayload(uuidStr)
                    }
                }
            }
            pos += 1 + adLen
        }
        return null
    }

    // ========================
    // L2CAP ATT connection
    // ========================

    private fun connectL2cap(bdaddr: ByteArray, bdaddrType: UByte): Int = memScoped {
        val fd = socket(AF_BLUETOOTH, SOCK_SEQPACKET, BTPROTO_L2CAP)
        if (fd < 0) return -1

        // Bind local address
        val localAddr = alloc<sockaddr_l2>()
        memset(localAddr.ptr, 0, sizeOf<sockaddr_l2>().toULong())
        localAddr.l2_family = AF_BLUETOOTH.toUShort()
        localAddr.l2_cid = ATT_CID.toUShort()
        localAddr.l2_bdaddr_type = BDADDR_LE_PUBLIC.toUByte()

        bind(fd, localAddr.ptr.reinterpret(), sizeOf<sockaddr_l2>().toUInt())

        // Connect to remote
        val remoteAddr = alloc<sockaddr_l2>()
        memset(remoteAddr.ptr, 0, sizeOf<sockaddr_l2>().toULong())
        remoteAddr.l2_family = AF_BLUETOOTH.toUShort()
        remoteAddr.l2_cid = ATT_CID.toUShort()
        remoteAddr.l2_bdaddr_type = bdaddrType

        // Copy bdaddr bytes
        bdaddr.usePinned { pinned ->
            platform.posix.memcpy(remoteAddr.l2_bdaddr.ptr, pinned.addressOf(0), 6u)
        }

        val result = connect(fd, remoteAddr.ptr.reinterpret(), sizeOf<sockaddr_l2>().toUInt())
        if (result < 0) {
            log("L2CAP connect failed: errno=${platform.posix.errno}")
            close(fd)
            return -1
        }

        log("L2CAP connected to ${bdaddr.reversed().toByteArray().toHexString()}")
        fd
    }

    /**
     * Connect to a peer via L2CAP ATT and perform GATT service discovery
     * to find the MeshLink Data Write characteristic handle.
     *
     * Returns a [GattConnection] with the discovered handle, or `null` if
     * the connection fails or the MeshLink service is not found.
     */
    private fun connectAndDiscover(bdaddr: ByteArray, bdaddrType: UByte): GattConnection? {
        val fd = connectL2cap(bdaddr, bdaddrType)
        if (fd < 0) return null

        val discovery = AttServiceDiscovery(fd)
        val handles = discovery.discoverMeshLinkService()
        if (handles == null) {
            log("MeshLink GATT service not found on remote device")
            close(fd)
            return null
        }

        log(
            "Discovered MeshLink service: handles ${handles.serviceStartHandle}.." +
                "${handles.serviceEndHandle}, dataWrite=0x" +
                handles.dataWriteHandle.toString(16).padStart(4, '0'),
        )
        return GattConnection(fd, handles.dataWriteHandle)
    }

    // ========================
    // Peer sweep (timeout detection)
    // ========================

    private suspend fun peerSweepLoop() {
        while (scope.isActive) {
            delay(PEER_SWEEP_INTERVAL_MS)
            val now = io.meshlink.util.currentTimeMillis()
            val timedOut = knownPeers.entries.filter { (_, peer) ->
                now - peer.lastSeenMillis > PEER_TIMEOUT_MS
            }
            for ((key, peer) in timedOut) {
                knownPeers.remove(key)
                val peerHex = peer.peerId.toHexString()
                val conn = gattConnections.remove(peerHex)
                if (conn != null) close(conn.fd)
                _peerLostEvents.tryEmit(PeerLostEvent(peer.peerId))
            }
        }
    }

    // ========================
    // Helpers
    // ========================

    private fun generatePeerId(): ByteArray = Random.nextBytes(8)

    private fun derivePeerIdFromBdaddr(bdaddr: ByteArray): ByteArray {
        // Pad the 6-byte BD_ADDR to an 8-byte peer ID (zero-padded, reversed for readability)
        val id = ByteArray(12)
        bdaddr.reversed().toByteArray().copyInto(id, 0, 0, minOf(6, bdaddr.size))
        return id
    }

    private fun log(msg: String) {
        println("[$TAG] $msg")
    }
}

private fun ByteArray.toHexString(): String =
    joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

/**
 * Convert a UUID string (e.g. "4d455348-0000-1000-8000-00805f9b34fb")
 * to a 16-byte little-endian BLE wire format array.
 *
 * BLE transmits 128-bit UUIDs in little-endian byte order (LSB first),
 * which is the reverse of the big-endian hex representation in the
 * standard UUID string format.
 */
private fun uuidToLittleEndianBytes(uuid: String): ByteArray =
    uuid.replace("-", "")
        .chunked(2)
        .map { it.toInt(16).toByte() }
        .reversed()
        .toByteArray()

/**
 * Convert a 16-byte little-endian BLE wire format array back to a
 * standard UUID string (8-4-4-4-12 hex format).
 */
private fun littleEndianBytesToUuid(bytes: ByteArray): String {
    val hex = bytes.reversed().joinToString("") {
        (it.toInt() and 0xFF).toString(16).padStart(2, '0')
    }
    return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-" +
        "${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20, 32)}"
}
