package io.meshlink.sample

import io.meshlink.transport.AdvertisementEvent
import io.meshlink.transport.BleTransport
import io.meshlink.transport.GattConstants
import io.meshlink.transport.GattPeerIdFraming
import io.meshlink.transport.IncomingData
import io.meshlink.transport.PeerLostEvent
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
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.exceptions.DBusExecutionException
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.interfaces.ObjectManager
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import kotlin.random.Random

// ── BlueZ D-Bus interface definitions ────────────────────────────

@DBusInterfaceName("org.bluez.Adapter1")
interface BluezAdapter1 : DBusInterface {
    fun StartDiscovery()
    fun StopDiscovery()
    fun SetDiscoveryFilter(properties: Map<String, Variant<*>>)
}

@DBusInterfaceName("org.bluez.Device1")
interface BluezDevice1 : DBusInterface {
    fun Connect()
    fun Disconnect()
}

@DBusInterfaceName("org.bluez.GattManager1")
interface BluezGattManager1 : DBusInterface {
    fun RegisterApplication(application: DBusPath, options: Map<String, Variant<*>>)
    fun UnregisterApplication(application: DBusPath)
}

@DBusInterfaceName("org.bluez.LEAdvertisingManager1")
interface BluezLEAdvManager1 : DBusInterface {
    fun RegisterAdvertisement(advertisement: DBusPath, options: Map<String, Variant<*>>)
    fun UnregisterAdvertisement(advertisement: DBusPath)
}

@DBusInterfaceName("org.bluez.GattCharacteristic1")
interface BluezGattChar1 : DBusInterface {
    fun ReadValue(options: Map<String, Variant<*>>): List<Byte>
    fun WriteValue(value: List<Byte>, options: Map<String, Variant<*>>)
    fun StartNotify()
    fun StopNotify()
}

@DBusInterfaceName("org.bluez.GattService1")
interface BluezGattService1 : DBusInterface

@DBusInterfaceName("org.bluez.LEAdvertisement1")
interface BluezLEAdv1 : DBusInterface {
    fun Release()
}

// ── Permission check result ──────────────────────────────────────

data class BlePermissionCheck(
    val allOk: Boolean,
    val errors: List<String>,
    val warnings: List<String>
)

// ── JVM BLE Transport ────────────────────────────────────────────

/**
 * JVM BLE transport using BlueZ D-Bus API via dbus-java.
 *
 * Mirrors [io.meshlink.transport.LinuxBleTransport] but uses the
 * dbus-java library instead of Kotlin/Native cinterop with libsystemd.
 * Runs on any Linux JVM with BlueZ (bluetoothd) active.
 */
class JvmBleTransport(
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default)
) : BleTransport {

    companion object {
        private const val TAG = "JvmBle"
        private const val BLUEZ = "org.bluez"
        private const val ADAPTER_IFACE = "org.bluez.Adapter1"
        private const val DEVICE_IFACE = "org.bluez.Device1"
        private const val PEER_TIMEOUT_MS = 10_000L
        private const val PEER_SWEEP_INTERVAL_MS = 3_000L
        private const val APP_ROOT = "/io/meshlink/gatt"
        private const val SERVICE_PATH = "$APP_ROOT/service0"
        private const val ADV_PATH = "/io/meshlink/adv0"
        /** Bluetooth Base UUID suffix — all SIG-assigned UUIDs (GAP, GATT, etc.) end with this. */
        private const val BT_BASE_UUID_SUFFIX = "-0000-1000-8000-00805f9b34fb"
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

    private var connection: DBusConnection? = null
    private var adapterPath: String? = null
    private var peerSweepJob: Job? = null
    private var gattRegistered = false
    private var advRegistered = false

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
        log("Starting BLE via BlueZ D-Bus (JVM)")
        if (!ensureConnected()) return
        if (!ensureAdapter()) return
        if (!ensurePowered()) return
        setAdapterDiscoverable(true)
        registerGattServer()
        registerAdvertisement()
        subscribeToSignals()
        startDiscovery()
        peerSweepJob = scope.launch { peerSweepLoop() }
        log("BLE active via BlueZ D-Bus (JVM)")
    }

    override suspend fun stopAll() {
        log("Stopping all BLE activity")
        peerSweepJob?.cancel()
        peerSweepJob = null
        val conn = connection ?: return
        val ap = adapterPath
        try {
            if (ap != null) {
                val adapter = conn.getRemoteObject(BLUEZ, ap, BluezAdapter1::class.java)
                adapter.StopDiscovery()
            }
        } catch (_: Exception) { /* ignore */ }
        unregisterAdvertisement()
        unregisterGattServer()
        setAdapterDiscoverable(false)
        disconnectAllPeers()
        knownPeers.clear()
        connectedDevices.clear()
    }

    override suspend fun sendToPeer(peerId: ByteArray, data: ByteArray) {
        val peerHex = peerId.toHexString()
        val devicePath = resolveDevicePath(peerHex) ?: return
        ensureDeviceConnected(peerHex, devicePath)
        val charPath = findCharacteristic(devicePath, GattConstants.DATA_WRITE_UUID) ?: run {
            log("No DATA_WRITE characteristic for $peerHex")
            return
        }
        // Prepend our local peer ID (12 bytes) so the receiver can identify
        // the sender regardless of BLE address changes. Matches Android/iOS
        // transports which require this for RPA rotation handling.
        val framed = GattPeerIdFraming.frame(GattPeerIdFraming.meshPeerId(this), data)
        writeCharacteristic(charPath, framed)
    }

    // ── Permission check ─────────────────────────────────────────

    fun checkPermissions(): BlePermissionCheck {
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        try {
            val conn = DBusConnectionBuilder.forSystemBus().build()
            connection = conn
        } catch (e: Exception) {
            errors.add("Cannot connect to D-Bus: ${e.message}")
            return BlePermissionCheck(false, errors, warnings)
        }
        val adapter = findAdapter()
        if (adapter == null) {
            errors.add("No Bluetooth adapter found via BlueZ — check: systemctl status bluetooth")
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
        val conn = connection ?: return
        adapterPath ?: return
        conn.addSigHandler(Properties.PropertiesChanged::class.java) { signal ->
            if (signal.interfaceName == ADAPTER_IFACE) {
                val powered = signal.propertiesChanged["Powered"]
                if (powered != null) {
                    val value = powered.value as? Boolean ?: return@addSigHandler
                    _adapterEnabled.value = value
                    if (!value) {
                        log("Adapter powered off — emitting lost events for all peers")
                        emitLostEventsForAllPeers()
                    } else {
                        log("Adapter powered on")
                    }
                }
            }
        }
    }

    fun stopAdapterMonitoring() {
        try {
            connection?.disconnect()
        } catch (_: Exception) { /* ignore */ }
        connection = null
    }

    // ── Setup helpers ────────────────────────────────────────────

    private fun ensureConnected(): Boolean {
        if (connection != null) return true
        return try {
            connection = DBusConnectionBuilder.forSystemBus().build()
            true
        } catch (e: Exception) {
            log("Cannot open D-Bus system bus: ${e.message}")
            false
        }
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
        if (isAdapterPowered()) return true
        log("Adapter is not powered — attempting to power on")
        return setAdapterPowered(true)
    }

    private fun findAdapter(): String? {
        val conn = connection ?: return null
        return try {
            val om = conn.getRemoteObject(BLUEZ, "/", ObjectManager::class.java)
            val objects = om.GetManagedObjects()
            objects.entries.firstOrNull { (_, ifaces) ->
                ifaces.containsKey(ADAPTER_IFACE)
            }?.key?.path
        } catch (e: Exception) {
            log("GetManagedObjects failed: ${e.message}")
            null
        }
    }

    private fun isAdapterPowered(): Boolean {
        val conn = connection ?: return false
        val ap = adapterPath ?: return false
        return try {
            val props = conn.getRemoteObject(BLUEZ, ap, Properties::class.java)
            props.Get<Boolean>(ADAPTER_IFACE, "Powered")
        } catch (_: Exception) {
            false
        }
    }

    private fun setAdapterPowered(powered: Boolean): Boolean {
        val conn = connection ?: return false
        val ap = adapterPath ?: return false
        return try {
            val props = conn.getRemoteObject(BLUEZ, ap, Properties::class.java)
            props.Set(ADAPTER_IFACE, "Powered", Variant(powered))
            _adapterEnabled.value = powered
            true
        } catch (e: Exception) {
            log("Failed to set Powered=$powered: ${e.message}")
            false
        }
    }

    private fun setAdapterDiscoverable(discoverable: Boolean) {
        val conn = connection ?: return
        val ap = adapterPath ?: return
        try {
            val props = conn.getRemoteObject(BLUEZ, ap, Properties::class.java)
            if (discoverable) {
                // Set timeout to 0 (permanent) before enabling — BlueZ default is 180s.
                props.Set(ADAPTER_IFACE, "DiscoverableTimeout", Variant(UInt32(0)))
            }
            props.Set(ADAPTER_IFACE, "Discoverable", Variant(discoverable))
        } catch (_: Exception) { /* ignore */ }
    }

    // ── Discovery ────────────────────────────────────────────────

    private fun startDiscovery() {
        val conn = connection ?: return
        val ap = adapterPath ?: return
        try {
            val adapter = conn.getRemoteObject(BLUEZ, ap, BluezAdapter1::class.java)
            adapter.SetDiscoveryFilter(
                mapOf(
                    "Transport" to Variant("le"),
                    "UUIDs" to Variant(arrayOf(GattConstants.ADVERTISEMENT_UUID), "as"),
                    "DuplicateData" to Variant(true)
                )
            )
            adapter.StartDiscovery()
            log("Discovery started with MeshLink UUID filter")
        } catch (e: Exception) {
            log("StartDiscovery failed: ${e.message}")
        }
    }

    // ── Signal subscriptions ─────────────────────────────────────

    private fun subscribeToSignals() {
        val conn = connection ?: return
        conn.addSigHandler(ObjectManager.InterfacesAdded::class.java) { signal ->
            handleInterfacesAdded(signal)
        }
        conn.addSigHandler(ObjectManager.InterfacesRemoved::class.java) { signal ->
            handleInterfacesRemoved(signal)
        }
        conn.addSigHandler(Properties.PropertiesChanged::class.java) { signal ->
            if (signal.interfaceName == DEVICE_IFACE) {
                handleDevicePropertiesChanged(signal)
            }
        }
    }

    private fun handleInterfacesAdded(signal: ObjectManager.InterfacesAdded) {
        val path = signal.signalSource?.path ?: return
        val deviceProps = signal.interfaces?.get(DEVICE_IFACE) ?: return
        val payload = extractPayloadFromUuids(deviceProps) ?: return
        handleDeviceDiscovered(path, payload)
    }

    private fun handleInterfacesRemoved(signal: ObjectManager.InterfacesRemoved) {
        val path = signal.signalSource?.path ?: return
        val peer = knownPeers.remove(path) ?: return
        connectedDevices.remove(peer.peerId.toHexString())
        _peerLostEvents.tryEmit(PeerLostEvent(peer.peerId))
    }

    private fun handleDevicePropertiesChanged(signal: Properties.PropertiesChanged) {
        val path = signal.path ?: return
        val uuidsVariant = signal.propertiesChanged?.get("UUIDs") ?: return
        val payload = decodePayloadFromUuidList(uuidsVariant) ?: return
        handleDeviceDiscovered(path, payload)
    }

    private fun handleDeviceDiscovered(devicePath: String, advertisementPayload: ByteArray) {
        if (advertisementPayload.size < 16) return
        val now = io.meshlink.util.currentTimeMillis()
        val peerId = advertisementPayload.copyOfRange(4, 16)
        val existing = knownPeers[devicePath]
        if (existing != null) {
            existing.lastSeenMillis = now
            existing.advertisementPayload = advertisementPayload
        } else {
            log("Peer discovered: ${peerId.toHexString()} at $devicePath")
            knownPeers[devicePath] = TrackedPeer(peerId, devicePath, now, advertisementPayload)
        }
        _advertisementEvents.tryEmit(AdvertisementEvent(peerId, advertisementPayload))
    }

    // ── Payload extraction from UUIDs ────────────────────────────

    private fun extractPayloadFromUuids(deviceProps: Map<String, Variant<*>>): ByteArray? {
        val uuidsVariant = deviceProps["UUIDs"] ?: return null
        return decodePayloadFromUuidList(uuidsVariant)
    }

    @Suppress("UNCHECKED_CAST")
    private fun decodePayloadFromUuidList(uuidsVariant: Variant<*>): ByteArray? {
        val uuids = when (val v = uuidsVariant.value) {
            is Array<*> -> v.filterIsInstance<String>()
            is List<*> -> v.filterIsInstance<String>()
            else -> return null
        }
        val advLower = GattConstants.ADVERTISEMENT_UUID.lowercase()
        val svcLower = GattConstants.SERVICE_UUID.lowercase()
        for (uuid in uuids) {
            val lower = uuid.lowercase()
            if (lower == advLower || lower == svcLower) continue
            if (lower.length != 36) continue
            // Skip standard Bluetooth SIG UUIDs (GAP, GATT, etc.) which share
            // the Base UUID suffix. Only MeshLink payload UUIDs should pass.
            if (lower.endsWith(BT_BASE_UUID_SUFFIX)) continue
            return try {
                GattConstants.uuidToPayload(lower)
            } catch (_: Exception) {
                null
            }
        }
        return null
    }

    // ── GATT server ──────────────────────────────────────────────

    private fun registerGattServer() {
        val conn = connection ?: return
        val ap = adapterPath ?: return
        try {
            conn.exportObject(gattApplication)
            conn.exportObject(gattService)
            charPaths.forEach { (path, char) -> conn.exportObject(char) }
            val gattMgr = conn.getRemoteObject(BLUEZ, ap, BluezGattManager1::class.java)
            gattMgr.RegisterApplication(DBusPath(APP_ROOT), emptyMap())
            gattRegistered = true
            log("GATT server registered")
        } catch (e: Exception) {
            log("GATT server registration failed: ${e.message}")
        }
    }

    private fun unregisterGattServer() {
        if (!gattRegistered) return
        val conn = connection ?: return
        val ap = adapterPath ?: return
        try {
            val gattMgr = conn.getRemoteObject(BLUEZ, ap, BluezGattManager1::class.java)
            gattMgr.UnregisterApplication(DBusPath(APP_ROOT))
        } catch (_: Exception) { /* ignore */ }
        try {
            conn.unExportObject(APP_ROOT)
            conn.unExportObject(SERVICE_PATH)
            charPaths.keys.forEach { conn.unExportObject(it) }
        } catch (_: Exception) { /* ignore */ }
        gattRegistered = false
    }

    private val gattApplication = object : ObjectManager {
        override fun getObjectPath() = APP_ROOT
        override fun GetManagedObjects(): Map<DBusPath, Map<String, Map<String, Variant<*>>>> {
            val objects = mutableMapOf<DBusPath, Map<String, Map<String, Variant<*>>>>()
            objects[DBusPath(SERVICE_PATH)] = mapOf(
                "org.bluez.GattService1" to mapOf(
                    "UUID" to Variant(GattConstants.SERVICE_UUID),
                    "Primary" to Variant(true)
                )
            )
            val chars = listOf(
                Triple("$SERVICE_PATH/char0", GattConstants.CONTROL_WRITE_UUID, arrayOf("write", "write-without-response")),
                Triple("$SERVICE_PATH/char1", GattConstants.CONTROL_NOTIFY_UUID, arrayOf("notify")),
                Triple("$SERVICE_PATH/char2", GattConstants.DATA_WRITE_UUID, arrayOf("write", "write-without-response")),
                Triple("$SERVICE_PATH/char3", GattConstants.DATA_NOTIFY_UUID, arrayOf("notify"))
            )
            for ((path, uuid, flags) in chars) {
                objects[DBusPath(path)] = mapOf(
                    "org.bluez.GattCharacteristic1" to mapOf(
                        "UUID" to Variant(uuid),
                        "Service" to Variant(DBusPath(SERVICE_PATH)),
                        "Flags" to Variant(flags, "as")
                    )
                )
            }
            return objects
        }
    }

    private val gattService = object : BluezGattService1, Properties {
        override fun getObjectPath() = SERVICE_PATH
        override fun isRemote() = false
        @Suppress("UNCHECKED_CAST")
        override fun <A : Any?> Get(interfaceName: String, propertyName: String): A = when (propertyName) {
            "UUID" -> GattConstants.SERVICE_UUID as A
            "Primary" -> true as A
            else -> throw DBusExecutionException("Unknown property: $propertyName")
        }
        override fun <A : Any?> Set(interfaceName: String, propertyName: String, value: A) {}
        override fun GetAll(interfaceName: String): Map<String, Variant<*>> = mapOf(
            "UUID" to Variant(GattConstants.SERVICE_UUID),
            "Primary" to Variant(true)
        )
    }

    private val charPaths: Map<String, DBusInterface> by lazy {
        mapOf(
            "$SERVICE_PATH/char0" to makeChar("$SERVICE_PATH/char0", GattConstants.CONTROL_WRITE_UUID, listOf("write", "write-without-response"), true),
            "$SERVICE_PATH/char1" to makeChar("$SERVICE_PATH/char1", GattConstants.CONTROL_NOTIFY_UUID, listOf("notify"), false),
            "$SERVICE_PATH/char2" to makeChar("$SERVICE_PATH/char2", GattConstants.DATA_WRITE_UUID, listOf("write", "write-without-response"), true),
            "$SERVICE_PATH/char3" to makeChar("$SERVICE_PATH/char3", GattConstants.DATA_NOTIFY_UUID, listOf("notify"), false)
        )
    }

    private fun makeChar(path: String, uuid: String, flags: List<String>, writable: Boolean): DBusInterface {
        return object : BluezGattChar1, Properties {
            override fun getObjectPath() = path
            override fun isRemote() = false
            override fun ReadValue(options: Map<String, Variant<*>>) = emptyList<Byte>()
            override fun WriteValue(value: List<Byte>, options: Map<String, Variant<*>>) {
                if (!writable) {
                    log("GATT server: WriteValue on non-writable char $path")
                    return
                }
                val bytes = ByteArray(value.size) { value[it] }
                log("GATT server: WriteValue ${bytes.size}B on $path")
                val unframed = GattPeerIdFraming.unframe(bytes)
                if (unframed == null) {
                    log("GATT server: frame too short (${bytes.size}B), ignoring")
                    return
                }
                // Register the sender in knownPeers if not already known.
                // This handles the case where Android connects to our GATT
                // server before we discover it via BLE scanning.
                val devicePath = extractDevicePathFromOptions(options)
                if (devicePath != null) {
                    val peerHex = unframed.senderPeerId.toHexString()
                    val existing = knownPeers.values.any { it.peerId.toHexString() == peerHex }
                    if (!existing) {
                        val now = io.meshlink.util.currentTimeMillis()
                        knownPeers[devicePath] = TrackedPeer(
                            unframed.senderPeerId, devicePath, now, ByteArray(0)
                        )
                        log("GATT server: registered unknown peer $peerHex at $devicePath")
                    }
                }
                _incomingData.tryEmit(IncomingData(unframed.senderPeerId, unframed.payload))
            }
            override fun StartNotify() {}
            override fun StopNotify() {}
            @Suppress("UNCHECKED_CAST")
            override fun <A : Any?> Get(interfaceName: String, propertyName: String): A = when (propertyName) {
                "UUID" -> uuid as A
                "Service" -> DBusPath(SERVICE_PATH) as A
                "Flags" -> flags.toTypedArray() as A
                else -> throw DBusExecutionException("Unknown property: $propertyName")
            }
            override fun <A : Any?> Set(interfaceName: String, propertyName: String, value: A) {}
            override fun GetAll(interfaceName: String): Map<String, Variant<*>> = mapOf(
                "UUID" to Variant(uuid),
                "Service" to Variant(DBusPath(SERVICE_PATH)),
                "Flags" to Variant(flags.toTypedArray(), "as")
            )
        }
    }

    private fun extractDevicePathFromOptions(options: Map<String, Variant<*>>): String? {
        val dev = options["device"]?.value ?: return null
        return when (dev) {
            is DBusPath -> dev.path
            is String -> dev
            else -> null
        }
    }

    // ── LE advertisement ─────────────────────────────────────────

    private fun registerAdvertisement() {
        val conn = connection ?: return
        val ap = adapterPath ?: return
        try {
            conn.exportObject(leAdvertisement)
            val advMgr = conn.getRemoteObject(BLUEZ, ap, BluezLEAdvManager1::class.java)
            advMgr.RegisterAdvertisement(DBusPath(ADV_PATH), emptyMap())
            advRegistered = true
            log("LE advertisement registered")
        } catch (e: Exception) {
            log("LE advertisement registration failed: ${e.message}")
        }
    }

    private fun unregisterAdvertisement() {
        if (!advRegistered) return
        val conn = connection ?: return
        val ap = adapterPath ?: return
        try {
            val advMgr = conn.getRemoteObject(BLUEZ, ap, BluezLEAdvManager1::class.java)
            advMgr.UnregisterAdvertisement(DBusPath(ADV_PATH))
        } catch (_: Exception) { /* ignore */ }
        try {
            conn.unExportObject(ADV_PATH)
        } catch (_: Exception) { /* ignore */ }
        advRegistered = false
    }

    private val leAdvertisement = object : BluezLEAdv1, Properties {
        override fun getObjectPath() = ADV_PATH
        override fun isRemote() = false
        override fun Release() {
            advRegistered = false
        }
        @Suppress("UNCHECKED_CAST")
        override fun <A : Any?> Get(interfaceName: String, propertyName: String): A = when (propertyName) {
            "Type" -> "peripheral" as A
            "ServiceUUIDs" -> buildAdvUuids() as A
            else -> throw DBusExecutionException("Unknown property: $propertyName")
        }
        override fun <A : Any?> Set(interfaceName: String, propertyName: String, value: A) {}
        override fun GetAll(interfaceName: String): Map<String, Variant<*>> = mapOf(
            "Type" to Variant("peripheral"),
            "ServiceUUIDs" to Variant(buildAdvUuids(), "as")
        )
    }

    private fun buildAdvUuids(): Array<String> {
        val uuids = mutableListOf(GattConstants.ADVERTISEMENT_UUID)
        if (advertisementServiceData.size == 16) {
            uuids.add(GattConstants.payloadToUuid(advertisementServiceData))
        }
        return uuids.toTypedArray()
    }

    // ── GATT client operations ───────────────────────────────────

    private fun resolveDevicePath(peerHex: String): String? {
        connectedDevices[peerHex]?.let { return it }
        knownPeers.values.firstOrNull { it.peerId.toHexString() == peerHex }?.let { return it.devicePath }
        log("No known device for peer $peerHex")
        return null
    }

    /**
     * Resolve a peer ID to a BLE MAC address extracted from the BlueZ device path.
     * Returns "AA:BB:CC:DD:EE:FF" format, or null if the peer is unknown.
     */
    fun resolveBleAddress(peerId: ByteArray): String? {
        val peerHex = peerId.toHexString()
        val path = resolveDevicePath(peerHex) ?: return null
        val addrPart = path.substringAfterLast("/dev_", "")
        if (addrPart.isEmpty()) return null
        return addrPart.replace('_', ':')
    }

    private fun ensureDeviceConnected(peerHex: String, devicePath: String) {
        if (connectedDevices.containsKey(peerHex)) return
        val conn = connection ?: return
        try {
            val device = conn.getRemoteObject(BLUEZ, devicePath, BluezDevice1::class.java)
            device.Connect()
            connectedDevices[peerHex] = devicePath
        } catch (e: Exception) {
            val msg = e.message ?: ""
            when {
                // Already connected is not an error — record the mapping and proceed.
                msg.contains("AlreadyConnected") -> connectedDevices[peerHex] = devicePath
                // Connection already in progress — don't retry immediately.
                msg.contains("InProgress") -> log("Connection to $peerHex already in progress")
                else -> log("Failed to connect to $peerHex: $msg")
            }
        }
    }

    private fun findCharacteristic(devicePath: String, uuid: String): String? {
        waitForServicesResolved(devicePath)
        val conn = connection ?: return null
        return try {
            val om = conn.getRemoteObject(BLUEZ, "/", ObjectManager::class.java)
            val objects = om.GetManagedObjects()
            objects.entries.firstOrNull { (path, ifaces) ->
                path.path.startsWith(devicePath) &&
                    ifaces["org.bluez.GattCharacteristic1"]?.get("UUID")
                        ?.value?.toString()?.equals(uuid, ignoreCase = true) == true
            }?.key?.path
        } catch (e: Exception) {
            log("findCharacteristic failed: ${e.message}")
            null
        }
    }

    private fun waitForServicesResolved(devicePath: String) {
        val conn = connection ?: return
        val props = conn.getRemoteObject(BLUEZ, devicePath, Properties::class.java)
        repeat(50) { i ->
            try {
                val resolved = props.Get<Boolean>(DEVICE_IFACE, "ServicesResolved")
                if (resolved) return
            } catch (_: Exception) { /* not ready yet */ }
            // Yield to other coroutines instead of hard-blocking the thread.
            try { Thread.sleep(100) } catch (_: InterruptedException) { return }
        }
        log("Timed out waiting for ServicesResolved on $devicePath")
    }

    private fun writeCharacteristic(charPath: String, data: ByteArray) {
        val conn = connection ?: return
        try {
            val char = conn.getRemoteObject(BLUEZ, charPath, BluezGattChar1::class.java)
            char.WriteValue(data.toList(), mapOf("type" to Variant("request")))
        } catch (e: Exception) {
            log("WriteValue failed on $charPath: ${e.message}")
        }
    }

    private fun disconnectAllPeers() {
        val conn = connection ?: return
        for ((_, devicePath) in connectedDevices) {
            try {
                val device = conn.getRemoteObject(BLUEZ, devicePath, BluezDevice1::class.java)
                device.Disconnect()
            } catch (_: Exception) { /* ignore */ }
        }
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
                val conn = connection
                if (conn != null) {
                    try {
                        val device = conn.getRemoteObject(BLUEZ, peer.devicePath, BluezDevice1::class.java)
                        device.Disconnect()
                    } catch (_: Exception) { /* ignore */ }
                }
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

/** Derive a 12-byte peer ID from a BlueZ device object path (e.g. /org/bluez/hci0/dev_AA_BB_CC_DD_EE_FF). */
private fun derivePeerIdFromDevicePath(path: String): ByteArray {
    val addrPart = path.substringAfterLast("/dev_", "")
    val bytes = addrPart.split("_").mapNotNull { it.toIntOrNull(16)?.toByte() }
    val peerId = ByteArray(12)
    bytes.toByteArray().copyInto(peerId, 0, 0, minOf(bytes.size, 12))
    return peerId
}

private fun ByteArray.toHexString(): String =
    joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
