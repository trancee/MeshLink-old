@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.meshlink.transport

import cnames.structs.sd_bus_message
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
import sdbus.sd_bus_error_free
import sdbus.sd_bus_get_property_trivial
import sdbus.sd_bus_message_unref
import kotlin.random.Random

/** Result of a pre-flight BLE permission and capability check. */
data class BlePermissionCheck(
    val allOk: Boolean,
    val errors: List<String>,
    val warnings: List<String>
)

/**
 * Linux BLE transport using BlueZ D-Bus API.
 *
 * Communicates with `bluetoothd` over the system D-Bus bus:
 * - Scanning via `Adapter1.StartDiscovery` with UUID filter
 * - Advertising via `LEAdvertisingManager1.RegisterAdvertisement`
 * - GATT server via `GattManager1.RegisterApplication`
 * - GATT client via `Device1.Connect` + `GattCharacteristic1.WriteValue`
 * - Adapter monitoring via `PropertiesChanged` signals
 *
 * No special capabilities required (unlike raw HCI sockets).
 *
 * @param scope Coroutine scope for background tasks
 */
class LinuxBleTransport(
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default)
) : BleTransport {

    companion object {
        private const val TAG = "LinuxBle"
        private const val PEER_SWEEP_INTERVAL_MS = 3_000L
    }

    override val localPeerId: ByteArray = Random.nextBytes(12)
    override var advertisementServiceData: ByteArray = ByteArray(0)

    private val _advertisementEvents = MutableSharedFlow<AdvertisementEvent>(replay = 1, extraBufferCapacity = 64)
    override val advertisementEvents: Flow<AdvertisementEvent> = _advertisementEvents.asSharedFlow()

    private val _peerLostEvents = MutableSharedFlow<PeerLostEvent>(extraBufferCapacity = 64)
    override val peerLostEvents: Flow<PeerLostEvent> = _peerLostEvents.asSharedFlow()

    private val _incomingData = MutableSharedFlow<IncomingData>(extraBufferCapacity = 64)
    override val incomingData: Flow<IncomingData> = _incomingData.asSharedFlow()

    private val _adapterEnabled = MutableStateFlow(false)
    val adapterEnabled: StateFlow<Boolean> = _adapterEnabled.asStateFlow()

    private val dbus = BluezDBus(scope)
    private val deviceManager = LinuxBleDeviceManager(dbus, _advertisementEvents, _peerLostEvents)
    private var signalHandler: LinuxBleSignalHandler? = null
    private var gattServer: BluezGattServer? = null
    private var advertiser: BluezAdvertiser? = null
    private var adapterPath: String? = null
    private var peerSweepJob: Job? = null
    private var adapterMonitorJob: Job? = null
    private var bleRequested = false

    // ── BleTransport lifecycle ───────────────────────────────────

    override suspend fun startAdvertisingAndScanning() {
        log("Starting BLE via BlueZ D-Bus")
        bleRequested = true
        if (!ensureConnected()) return
        if (!ensureAdapter()) return
        startAdapterMonitoring()
        if (!ensurePowered()) return
        setAdapterDiscoverable(true)
        if (!registerGattServer()) {
            log("GATT registration failed — reconnecting bus and retrying")
            dbus.close()
            if (!ensureConnected()) return
            if (!registerGattServer()) return
        }
        if (!registerAdvertiser()) {
            log("Advertisement registration failed — continuing without advertising")
        }
        val handler = LinuxBleSignalHandler(
            dbus = dbus,
            deviceManager = deviceManager,
            peerLostEvents = _peerLostEvents,
            adapterEnabled = _adapterEnabled,
            scope = scope,
            bleRequested = { bleRequested },
            onAdapterPoweredOn = { startAdvertisingAndScanning() }
        )
        handler.subscribe(adapterPath)
        signalHandler = handler
        startDiscovery()
        peerSweepJob = scope.launch { peerSweepLoop() }
        log("BLE active via BlueZ D-Bus")
    }

    override suspend fun stopAll() {
        log("Stopping all BLE activity")
        bleRequested = false
        peerSweepJob?.cancel()
        peerSweepJob = null
        stopDiscovery()
        val ap = adapterPath
        if (ap != null) {
            advertiser?.unregister(ap)
            advertiser = null
            gattServer?.unregister(ap)
            gattServer = null
            setAdapterDiscoverable(false)
        }
        deviceManager.disconnectAllPeers()
        deviceManager.knownPeers.clear()
        deviceManager.connectedDevices.clear()
    }

    override suspend fun sendToPeer(peerId: ByteArray, data: ByteArray) {
        val peerHex = peerId.toHexString()
        val devicePath = deviceManager.resolveDevicePath(peerHex) ?: return
        deviceManager.ensureDeviceConnected(peerHex, devicePath)
        val charPath = deviceManager.findCharacteristic(devicePath, GattConstants.DATA_WRITE_UUID) ?: return
        // Prepend our local peer ID (12 bytes) so the receiver can identify
        // the sender regardless of BLE address changes. Matches Android/iOS
        // transports which require this for RPA rotation handling.
        val framed = GattPeerIdFraming.frame(GattPeerIdFraming.meshPeerId(this), data)
        deviceManager.writeCharacteristic(charPath, framed)
    }

    // ── Permission check ─────────────────────────────────────────

    fun checkPermissions(): BlePermissionCheck {
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        if (!dbus.isConnected() && !dbus.open()) {
            errors.add("Cannot connect to D-Bus — ensure bluetoothd is running")
            return BlePermissionCheck(false, errors, warnings)
        }
        val adapter = findAdapter()
        if (adapter == null) {
            errors.add(
                "No Bluetooth adapter found via BlueZ — " +
                    "check: systemctl status bluetooth"
            )
            return BlePermissionCheck(false, errors, warnings)
        }
        adapterPath = adapter
        val powered = isAdapterPowered()
        _adapterEnabled.value = powered
        if (!powered) {
            warnings.add("Adapter is not powered — will attempt to power on at start")
        }
        return BlePermissionCheck(errors.isEmpty(), errors, warnings)
    }

    // ── Adapter monitoring ───────────────────────────────────────

    fun startAdapterMonitoring() {
        if (adapterMonitorJob != null) return
        if (!dbus.isConnected() && !dbus.open()) return
        adapterMonitorJob = Job()
    }

    fun stopAdapterMonitoring() {
        adapterMonitorJob?.cancel()
        adapterMonitorJob = null
        dbus.close()
    }

    /**
     * Resolve a peer ID to a BLE MAC address extracted from the BlueZ device path.
     * Returns "AA:BB:CC:DD:EE:FF" format, or null if the peer is unknown.
     */
    fun resolveBleAddress(peerId: ByteArray): String? = deviceManager.resolveBleAddress(peerId)

    // ── Startup helpers ──────────────────────────────────────────

    private fun ensureConnected(): Boolean {
        if (dbus.isConnected()) return true
        if (dbus.open()) return true
        log("Cannot open D-Bus system bus — is bluetoothd running?")
        return false
    }

    private fun ensureAdapter(): Boolean {
        if (adapterPath != null) return true
        adapterPath = findAdapter()
        if (adapterPath == null) {
            log("No Bluetooth adapter found via BlueZ")
            return false
        }
        log("Using adapter: $adapterPath")
        return true
    }

    private fun ensurePowered(): Boolean {
        val powered = isAdapterPowered()
        _adapterEnabled.value = powered
        if (powered) return true
        log("Adapter is not powered — attempting to power on")
        if (!setAdapterPowered(true)) {
            log("Failed to power on adapter")
            return false
        }
        _adapterEnabled.value = true
        return true
    }

    private fun registerGattServer(): Boolean {
        val server = BluezGattServer(dbus) { devicePath, data ->
            val unframed = GattPeerIdFraming.unframe(data) ?: return@BluezGattServer
            if (devicePath != null) {
                val peerHex = unframed.senderPeerId.toHexString()
                val existing = deviceManager.knownPeers.values.any { it.peerId.toHexString() == peerHex }
                if (!existing) {
                    val now = io.meshlink.util.currentTimeMillis()
                    deviceManager.knownPeers[devicePath] = LinuxBleDeviceManager.TrackedPeer(
                        unframed.senderPeerId, devicePath, now, ByteArray(0)
                    )
                    log("GATT server: registered unknown peer $peerHex at $devicePath")
                }
            }
            _incomingData.tryEmit(IncomingData(unframed.senderPeerId, unframed.payload))
        }
        if (server.register(adapterPath!!)) {
            gattServer = server
            log("GATT server registered")
            return true
        }
        log("Failed to register GATT server")
        return false
    }

    private fun registerAdvertiser(): Boolean {
        val adv = BluezAdvertiser(dbus)
        adv.updateServiceData(advertisementServiceData)
        if (adv.register(adapterPath!!)) {
            advertiser = adv
            log("LE advertisement registered")
            return true
        }
        log("Failed to register LE advertisement")
        return false
    }

    // ── Adapter discovery (ObjectManager) ────────────────────────

    private fun findAdapter(): String? {
        val reply = dbus.callMethod(
            BluezConstants.BLUEZ_SERVICE,
            "/",
            BluezConstants.OBJECT_MANAGER_IFACE,
            "GetManagedObjects"
        )
        if (reply == null) {
            log("GetManagedObjects call failed — is bluetoothd running?")
            return null
        }
        val result = parseAdapterPath(reply)
        sd_bus_message_unref(reply)
        if (result == null) {
            log("No Adapter1 interface found in GetManagedObjects response")
        }
        return result
    }

    /** Parse GetManagedObjects reply to find the first Adapter1 path. */
    private fun parseAdapterPath(reply: CPointer<sd_bus_message>): String? {
        if (!reply.enterArray("{oa{sa{sv}}}")) {
            log("Failed to enter top-level array in GetManagedObjects reply")
            return null
        }
        while (reply.enterDictEntry("oa{sa{sv}}")) {
            val objPath = reply.readObjectPath()
            val hasAdapter = scanForInterface(reply, BluezConstants.ADAPTER_IFACE)
            reply.exitContainer()
            if (hasAdapter && objPath != null) {
                reply.exitContainer()
                return objPath
            }
        }
        reply.exitContainer()
        return null
    }

    /** Scan through an interface dict looking for a specific interface name. */
    private fun scanForInterface(msg: CPointer<sd_bus_message>, targetIface: String): Boolean {
        if (!msg.enterArray("{sa{sv}}")) return false
        var found = false
        while (msg.enterDictEntry("sa{sv}")) {
            val ifaceName = msg.readString()
            if (ifaceName == targetIface) found = true
            sdbus.sd_bus_message_skip(msg, "a{sv}")
            msg.exitContainer()
        }
        msg.exitContainer()
        return found
    }

    private fun isAdapterPowered(): Boolean {
        val ap = adapterPath ?: return false
        dbus.lockBus()
        try {
            return memScoped {
                val powered = alloc<kotlinx.cinterop.IntVar>()
                val err = alloc<sdbus.sd_bus_error>()
                val rc = sd_bus_get_property_trivial(
                    dbus.rawBus(),
                    BluezConstants.BLUEZ_SERVICE,
                    ap,
                    BluezConstants.ADAPTER_IFACE,
                    "Powered",
                    err.ptr,
                    'b'.code.toByte(),
                    powered.ptr
                )
                sd_bus_error_free(err.ptr)
                if (rc < 0) false else powered.value != 0
            }
        } finally {
            dbus.unlockBus()
        }
    }

    private fun setAdapterPowered(powered: Boolean): Boolean {
        val ap = adapterPath ?: return false
        return dbus.callMethodNoReply(
            BluezConstants.BLUEZ_SERVICE,
            ap,
            BluezConstants.PROPERTIES_IFACE,
            "Set"
        ) { msg ->
            msg.appendString(BluezConstants.ADAPTER_IFACE)
            msg.appendString("Powered")
            msg.openVariant("b")
            msg.appendBoolean(powered)
            msg.closeContainer()
        }
    }

    private fun setAdapterDiscoverable(discoverable: Boolean) {
        val ap = adapterPath ?: return
        if (discoverable) {
            // Set timeout to 0 (permanent) before enabling — BlueZ default is 180s.
            dbus.callMethodNoReply(
                BluezConstants.BLUEZ_SERVICE,
                ap,
                BluezConstants.PROPERTIES_IFACE,
                "Set"
            ) { msg ->
                msg.appendString(BluezConstants.ADAPTER_IFACE)
                msg.appendString("DiscoverableTimeout")
                msg.openVariant("u")
                memScoped {
                    val zero = alloc<kotlinx.cinterop.UIntVar>()
                    zero.value = 0u
                    sdbus.sd_bus_message_append_basic(
                        msg,
                        sdbus.SD_BUS_TYPE_UINT32.toByte(),
                        zero.ptr
                    )
                }
                msg.closeContainer()
            }
        }
        dbus.callMethodNoReply(
            BluezConstants.BLUEZ_SERVICE,
            ap,
            BluezConstants.PROPERTIES_IFACE,
            "Set"
        ) { msg ->
            msg.appendString(BluezConstants.ADAPTER_IFACE)
            msg.appendString("Discoverable")
            msg.openVariant("b")
            msg.appendBoolean(discoverable)
            msg.closeContainer()
        }
    }

    // ── Discovery ────────────────────────────────────────────────

    private fun startDiscovery() {
        val ap = adapterPath ?: return
        setDiscoveryFilter(ap)
        dbus.callMethodNoReply(
            BluezConstants.BLUEZ_SERVICE,
            ap,
            BluezConstants.ADAPTER_IFACE,
            "StartDiscovery"
        )
        log("Discovery started with MeshLink UUID filter")
    }

    private fun setDiscoveryFilter(ap: String) {
        dbus.callMethodNoReply(
            BluezConstants.BLUEZ_SERVICE,
            ap,
            BluezConstants.ADAPTER_IFACE,
            "SetDiscoveryFilter"
        ) { msg ->
            msg.openArray("{sv}")

            msg.openDictEntry("sv")
            msg.appendString("Transport")
            msg.openVariant("s")
            msg.appendString("le")
            msg.closeContainer()
            msg.closeContainer()

            msg.openDictEntry("sv")
            msg.appendString("UUIDs")
            msg.openVariant("as")
            msg.openArray("s")
            msg.appendString(GattConstants.ADVERTISEMENT_UUID)
            msg.closeContainer()
            msg.closeContainer()
            msg.closeContainer()

            msg.openDictEntry("sv")
            msg.appendString("DuplicateData")
            msg.openVariant("b")
            msg.appendBoolean(true)
            msg.closeContainer()
            msg.closeContainer()

            msg.closeContainer()
        }
    }

    private fun stopDiscovery() {
        val ap = adapterPath ?: return
        dbus.callMethodNoReply(
            BluezConstants.BLUEZ_SERVICE,
            ap,
            BluezConstants.ADAPTER_IFACE,
            "StopDiscovery"
        )
    }

    // ── Peer sweep ───────────────────────────────────────────────

    private suspend fun peerSweepLoop() {
        while (scope.isActive) {
            delay(PEER_SWEEP_INTERVAL_MS)
            deviceManager.sweepTimedOutPeers()
        }
    }

    private fun log(msg: String) {
        println("[$TAG] $msg")
    }
}

private fun ByteArray.toHexString(): String =
    joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
