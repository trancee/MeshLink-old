@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.meshlink.transport

import cnames.structs.sd_bus_message
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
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
import sdbus.SD_BUS_TYPE_ARRAY
import sdbus.SD_BUS_TYPE_BYTE
import sdbus.sd_bus_error_free
import sdbus.sd_bus_get_property_trivial
import sdbus.sd_bus_message_enter_container
import sdbus.sd_bus_message_exit_container
import sdbus.sd_bus_message_read_basic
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
        private const val PEER_TIMEOUT_MS = 10_000L
        private const val PEER_SWEEP_INTERVAL_MS = 3_000L
    }

    override val localPeerId: ByteArray = Random.nextBytes(12)
    override var advertisementServiceData: ByteArray = ByteArray(0)

    private val _advertisementEvents = MutableSharedFlow<AdvertisementEvent>(extraBufferCapacity = 64)
    override val advertisementEvents: Flow<AdvertisementEvent> = _advertisementEvents.asSharedFlow()

    private val _peerLostEvents = MutableSharedFlow<PeerLostEvent>(extraBufferCapacity = 64)
    override val peerLostEvents: Flow<PeerLostEvent> = _peerLostEvents.asSharedFlow()

    private val _incomingData = MutableSharedFlow<IncomingData>(extraBufferCapacity = 64)
    override val incomingData: Flow<IncomingData> = _incomingData.asSharedFlow()

    private val _adapterEnabled = MutableStateFlow(false)
    val adapterEnabled: StateFlow<Boolean> = _adapterEnabled.asStateFlow()

    private val dbus = BluezDBus(scope)
    private var gattServer: BluezGattServer? = null
    private var advertiser: BluezAdvertiser? = null
    private var adapterPath: String? = null
    private var peerSweepJob: Job? = null
    private var adapterMonitorJob: Job? = null
    private var bleRequested = false

    private val knownPeers = mutableMapOf<String, TrackedPeer>()
    private val connectedDevices = mutableMapOf<String, String>()

    private data class TrackedPeer(
        val peerId: ByteArray,
        val devicePath: String,
        var lastSeenMillis: Long,
        var advertisementPayload: ByteArray
    )

    // ── BleTransport lifecycle ───────────────────────────────────

    override suspend fun startAdvertisingAndScanning() {
        log("Starting BLE via BlueZ D-Bus")
        bleRequested = true
        if (!ensureConnected()) return
        if (!ensureAdapter()) return
        startAdapterMonitoring()
        if (!ensurePowered()) return
        registerGattServer()
        registerAdvertiser()
        subscribeToDeviceSignals()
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
        }
        disconnectAllPeers()
        knownPeers.clear()
        connectedDevices.clear()
    }

    override suspend fun sendToPeer(peerId: ByteArray, data: ByteArray) {
        val peerHex = peerId.toHexString()
        val devicePath = resolveDevicePath(peerHex) ?: return
        ensureDeviceConnected(peerHex, devicePath)
        val charPath = findCharacteristic(devicePath, GattConstants.DATA_WRITE_UUID) ?: return
        writeCharacteristic(charPath, data)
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
        dbus.matchSignal(
            BluezConstants.BLUEZ_SERVICE,
            adapterPath,
            BluezConstants.PROPERTIES_IFACE,
            "PropertiesChanged"
        ) { msg -> handleAdapterPropertiesChanged(msg) }
        adapterMonitorJob = Job()
    }

    fun stopAdapterMonitoring() {
        adapterMonitorJob?.cancel()
        adapterMonitorJob = null
        dbus.close()
    }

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

    private fun registerGattServer() {
        val server = BluezGattServer(dbus) { peerId, data ->
            _incomingData.tryEmit(IncomingData(peerId, data))
        }
        if (server.register(adapterPath!!)) {
            gattServer = server
            log("GATT server registered")
        } else {
            log("Failed to register GATT server")
        }
    }

    private fun registerAdvertiser() {
        val adv = BluezAdvertiser(dbus)
        adv.updateServiceData(advertisementServiceData)
        if (adv.register(adapterPath!!)) {
            advertiser = adv
            log("LE advertisement registered")
        } else {
            log("Failed to register LE advertisement")
        }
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
    private fun scanForInterface(
        msg: CPointer<sd_bus_message>,
        targetIface: String
    ): Boolean {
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

    // ── Signal handlers ──────────────────────────────────────────

    private fun subscribeToDeviceSignals() {
        dbus.matchSignal(
            BluezConstants.BLUEZ_SERVICE,
            null,
            BluezConstants.OBJECT_MANAGER_IFACE,
            "InterfacesAdded"
        ) { msg -> handleInterfacesAdded(msg) }

        dbus.matchSignal(
            BluezConstants.BLUEZ_SERVICE,
            null,
            BluezConstants.OBJECT_MANAGER_IFACE,
            "InterfacesRemoved"
        ) { msg -> handleInterfacesRemoved(msg) }

        dbus.addMatch(
            "type='signal',sender='org.bluez'," +
                "interface='org.freedesktop.DBus.Properties'," +
                "member='PropertiesChanged'," +
                "arg0='org.bluez.Device1'"
        ) { msg -> handleDevicePropertiesChanged(msg) }
    }

    private fun handleInterfacesAdded(msg: CPointer<sd_bus_message>) {
        val objPath = msg.readObjectPath() ?: return
        if (!msg.enterArray("{sa{sv}}")) return
        var serviceDataPayload: ByteArray? = null
        while (msg.enterDictEntry("sa{sv}")) {
            val ifaceName = msg.readString()
            if (ifaceName == BluezConstants.DEVICE_IFACE) {
                serviceDataPayload = extractServiceDataFromProperties(msg)
            } else {
                sdbus.sd_bus_message_skip(msg, "a{sv}")
            }
            msg.exitContainer()
        }
        msg.exitContainer()
        if (serviceDataPayload != null) {
            handleDeviceDiscovered(objPath, serviceDataPayload)
        }
    }

    private fun handleInterfacesRemoved(msg: CPointer<sd_bus_message>) {
        val objPath = msg.readObjectPath() ?: return
        val peer = knownPeers.remove(objPath) ?: return
        connectedDevices.remove(peer.peerId.toHexString())
        _peerLostEvents.tryEmit(PeerLostEvent(peer.peerId))
    }

    private fun handleAdapterPropertiesChanged(msg: CPointer<sd_bus_message>) {
        val ifaceName = msg.readString() ?: return
        if (ifaceName != BluezConstants.ADAPTER_IFACE) return
        if (!msg.enterArray("{sv}")) return
        while (msg.enterDictEntry("sv")) {
            val propName = msg.readString()
            if (propName == "Powered") {
                handlePoweredChanged(msg)
            } else {
                sdbus.sd_bus_message_skip(msg, "v")
            }
            msg.exitContainer()
        }
        msg.exitContainer()
    }

    private fun handlePoweredChanged(msg: CPointer<sd_bus_message>) {
        if (!msg.enterVariant()) return
        val powered = msg.readBoolean() ?: false
        msg.exitContainer()
        _adapterEnabled.value = powered
        if (!powered && bleRequested) {
            log("Adapter powered off — emitting lost events")
            emitLostEventsForAllPeers()
        } else if (powered && bleRequested) {
            log("Adapter powered on — restarting BLE")
            scope.launch(Dispatchers.IO) { startAdvertisingAndScanning() }
        }
    }

    private fun handleDevicePropertiesChanged(msg: CPointer<sd_bus_message>) {
        val path = sdbus.sd_bus_message_get_path(msg)?.toKString() ?: return
        val ifaceName = msg.readString() ?: return
        if (ifaceName != BluezConstants.DEVICE_IFACE) return
        if (!msg.enterArray("{sv}")) return
        while (msg.enterDictEntry("sv")) {
            val propName = msg.readString()
            if (propName == "ServiceData") {
                val payload = extractServiceDataVariant(msg)
                if (payload != null) {
                    handleDeviceDiscovered(path, payload)
                } else {
                    sdbus.sd_bus_message_skip(msg, "v")
                }
            } else {
                sdbus.sd_bus_message_skip(msg, "v")
            }
            msg.exitContainer()
        }
        msg.exitContainer()
    }

    private fun handleDeviceDiscovered(devicePath: String, serviceData: ByteArray) {
        val now = io.meshlink.util.currentTimeMillis()
        val peerId = derivePeerIdFromDevicePath(devicePath)
        val existing = knownPeers[devicePath]
        if (existing != null) {
            existing.lastSeenMillis = now
            existing.advertisementPayload = serviceData
        } else {
            knownPeers[devicePath] = TrackedPeer(
                peerId = peerId,
                devicePath = devicePath,
                lastSeenMillis = now,
                advertisementPayload = serviceData
            )
        }
        _advertisementEvents.tryEmit(
            AdvertisementEvent(
                peerId = peerId,
                advertisementPayload = serviceData
            )
        )
    }

    // ── GATT client operations ───────────────────────────────────

    private fun resolveDevicePath(peerHex: String): String? {
        val direct = connectedDevices[peerHex]
        if (direct != null) return direct
        val tracked = knownPeers.values.firstOrNull { it.peerId.toHexString() == peerHex }
        if (tracked != null) return tracked.devicePath
        log("No known device for peer $peerHex")
        return null
    }

    private fun ensureDeviceConnected(peerHex: String, devicePath: String) {
        if (connectedDevices.containsKey(peerHex)) return
        if (connectDevice(devicePath)) {
            connectedDevices[peerHex] = devicePath
        } else {
            log("Failed to connect to $peerHex")
        }
    }

    private fun connectDevice(devicePath: String): Boolean {
        return dbus.callMethodNoReply(
            BluezConstants.BLUEZ_SERVICE,
            devicePath,
            BluezConstants.DEVICE_IFACE,
            "Connect"
        )
    }

    private fun disconnectDevice(devicePath: String) {
        dbus.callMethodNoReply(
            BluezConstants.BLUEZ_SERVICE,
            devicePath,
            BluezConstants.DEVICE_IFACE,
            "Disconnect"
        )
    }

    private fun disconnectAllPeers() {
        for ((_, devicePath) in connectedDevices) {
            disconnectDevice(devicePath)
        }
    }

    /**
     * Find a GATT characteristic by UUID under a device path.
     * Only call after ServicesResolved = true.
     */
    private fun findCharacteristic(devicePath: String, uuid: String): String? {
        waitForServicesResolved(devicePath)
        val reply = dbus.callMethod(
            BluezConstants.BLUEZ_SERVICE,
            "/",
            BluezConstants.OBJECT_MANAGER_IFACE,
            "GetManagedObjects"
        ) ?: return null
        val result = parseCharacteristicPath(reply, devicePath, uuid)
        sd_bus_message_unref(reply)
        return result
    }

    private fun waitForServicesResolved(devicePath: String) {
        repeat(50) {
            if (isServicesResolved(devicePath)) return
            platform.posix.usleep(100_000u) // 100ms
        }
    }

    /** Parse GetManagedObjects to find a characteristic by UUID under a device. */
    private fun parseCharacteristicPath(
        reply: CPointer<sd_bus_message>,
        devicePath: String,
        uuid: String
    ): String? {
        if (!reply.enterArray("{oa{sa{sv}}}")) return null
        while (reply.enterDictEntry("oa{sa{sv}}")) {
            val objPath = reply.readObjectPath()
            val match = objPath != null &&
                objPath.startsWith(devicePath) &&
                matchesCharUuid(reply, uuid)
            reply.exitContainer()
            if (match) {
                reply.exitContainer()
                return objPath
            }
        }
        reply.exitContainer()
        return null
    }

    /** Check if an interface dict contains GattCharacteristic1 with the given UUID. */
    private fun matchesCharUuid(
        msg: CPointer<sd_bus_message>,
        uuid: String
    ): Boolean {
        if (!msg.enterArray("{sa{sv}}")) return false
        var matched = false
        while (msg.enterDictEntry("sa{sv}")) {
            val ifaceName = msg.readString()
            if (ifaceName == BluezConstants.GATT_CHAR_IFACE) {
                val charUuid = extractUuidFromProperties(msg)
                if (charUuid?.equals(uuid, ignoreCase = true) == true) {
                    matched = true
                }
            } else {
                sdbus.sd_bus_message_skip(msg, "a{sv}")
            }
            msg.exitContainer()
        }
        msg.exitContainer()
        return matched
    }

    private fun isServicesResolved(devicePath: String): Boolean {
        dbus.lockBus()
        try {
            return memScoped {
                val resolved = alloc<kotlinx.cinterop.IntVar>()
                val err = alloc<sdbus.sd_bus_error>()
                val rc = sd_bus_get_property_trivial(
                    dbus.rawBus(),
                    BluezConstants.BLUEZ_SERVICE,
                    devicePath,
                    BluezConstants.DEVICE_IFACE,
                    "ServicesResolved",
                    err.ptr,
                    'b'.code.toByte(),
                    resolved.ptr
                )
                sd_bus_error_free(err.ptr)
                if (rc < 0) false else resolved.value != 0
            }
        } finally {
            dbus.unlockBus()
        }
    }

    private fun writeCharacteristic(charPath: String, data: ByteArray) {
        dbus.callMethodNoReply(
            BluezConstants.BLUEZ_SERVICE,
            charPath,
            BluezConstants.GATT_CHAR_IFACE,
            "WriteValue"
        ) { msg ->
            appendByteArray(msg, data)
            appendWriteOptions(msg)
        }
    }

    private fun appendByteArray(msg: CPointer<sd_bus_message>, data: ByteArray) {
        msg.openArray("y")
        for (b in data) {
            memScoped {
                val byteVal = alloc<kotlinx.cinterop.ByteVar>()
                byteVal.value = b
                sdbus.sd_bus_message_append_basic(
                    msg,
                    SD_BUS_TYPE_BYTE.toByte(),
                    byteVal.ptr
                )
            }
        }
        msg.closeContainer()
    }

    private fun appendWriteOptions(msg: CPointer<sd_bus_message>) {
        msg.openArray("{sv}")
        msg.openDictEntry("sv")
        msg.appendString("type")
        msg.openVariant("s")
        msg.appendString("request")
        msg.closeContainer()
        msg.closeContainer()
        msg.closeContainer()
    }

    // ── Service data extraction ──────────────────────────────────

    private fun extractServiceDataFromProperties(msg: CPointer<sd_bus_message>): ByteArray? {
        if (!msg.enterArray("{sv}")) return null
        var result: ByteArray? = null
        while (msg.enterDictEntry("sv")) {
            val propName = msg.readString()
            if (propName == "ServiceData") {
                result = extractServiceDataVariant(msg)
            } else {
                sdbus.sd_bus_message_skip(msg, "v")
            }
            msg.exitContainer()
        }
        msg.exitContainer()
        return result
    }

    private fun extractServiceDataVariant(msg: CPointer<sd_bus_message>): ByteArray? {
        if (!msg.enterVariant()) return null
        val payload = tryParseServiceDataDict(msg, "{sv}") ?: tryParseServiceDataDict(msg, "{say}")
        msg.exitContainer()
        return payload
    }

    private fun tryParseServiceDataDict(
        msg: CPointer<sd_bus_message>,
        sig: String
    ): ByteArray? {
        if (sd_bus_message_enter_container(msg, SD_BUS_TYPE_ARRAY.toByte(), sig) < 0) return null
        var payload: ByteArray? = null
        while (msg.enterDictEntry(sig.removeSurrounding("{", "}"))) {
            val key = msg.readString()
            val isMeshLink = key?.equals(GattConstants.ADVERTISEMENT_UUID, ignoreCase = true) == true
            if (isMeshLink && sig == "{sv}") {
                if (msg.enterVariant()) {
                    payload = readByteArray(msg)
                    msg.exitContainer()
                }
            } else if (isMeshLink) {
                payload = readByteArray(msg)
            } else {
                sdbus.sd_bus_message_skip(msg, if (sig == "{sv}") "v" else "ay")
            }
            msg.exitContainer()
        }
        msg.exitContainer()
        return payload
    }

    private fun extractUuidFromProperties(msg: CPointer<sd_bus_message>): String? {
        if (!msg.enterArray("{sv}")) return null
        var uuid: String? = null
        while (msg.enterDictEntry("sv")) {
            val propName = msg.readString()
            if (propName == "UUID" && msg.enterVariant()) {
                uuid = msg.readString()
                msg.exitContainer()
            } else {
                sdbus.sd_bus_message_skip(msg, "v")
            }
            msg.exitContainer()
        }
        msg.exitContainer()
        return uuid
    }

    private fun readByteArray(msg: CPointer<sd_bus_message>): ByteArray? {
        if (sd_bus_message_enter_container(msg, SD_BUS_TYPE_ARRAY.toByte(), "y") < 0) return null
        val bytes = mutableListOf<Byte>()
        memScoped {
            val byteVal = alloc<kotlinx.cinterop.ByteVar>()
            while (sd_bus_message_read_basic(msg, SD_BUS_TYPE_BYTE.toByte(), byteVal.ptr) > 0) {
                bytes.add(byteVal.value)
            }
        }
        sd_bus_message_exit_container(msg)
        return bytes.toByteArray()
    }

    // ── Peer sweep ───────────────────────────────────────────────

    private suspend fun peerSweepLoop() {
        while (scope.isActive) {
            delay(PEER_SWEEP_INTERVAL_MS)
            sweepTimedOutPeers()
        }
    }

    private fun sweepTimedOutPeers() {
        val now = io.meshlink.util.currentTimeMillis()
        val timedOut = knownPeers.entries.filter { (_, peer) ->
            now - peer.lastSeenMillis > PEER_TIMEOUT_MS
        }
        for ((key, peer) in timedOut) {
            knownPeers.remove(key)
            val peerHex = peer.peerId.toHexString()
            if (connectedDevices.containsKey(peerHex)) {
                disconnectDevice(peer.devicePath)
                connectedDevices.remove(peerHex)
            }
            _peerLostEvents.tryEmit(PeerLostEvent(peer.peerId))
        }
    }

    private fun emitLostEventsForAllPeers() {
        for ((_, peer) in knownPeers) {
            _peerLostEvents.tryEmit(PeerLostEvent(peer.peerId))
        }
        knownPeers.clear()
        connectedDevices.clear()
    }

    private fun log(msg: String) {
        println("[$TAG] $msg")
    }
}

private fun ByteArray.toHexString(): String =
    joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
