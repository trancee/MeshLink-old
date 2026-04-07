@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package io.meshlink.transport

import io.meshlink.util.ByteArrayKey
import io.meshlink.util.toHex
import io.meshlink.util.toKey
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import platform.CoreBluetooth.CBATTErrorSuccess
import platform.CoreBluetooth.CBATTRequest
import platform.CoreBluetooth.CBAdvertisementDataServiceUUIDsKey
import platform.CoreBluetooth.CBCentralManager
import platform.CoreBluetooth.CBCentralManagerDelegateProtocol
import platform.CoreBluetooth.CBCentralManagerScanOptionAllowDuplicatesKey
import platform.CoreBluetooth.CBCentralManagerStatePoweredOn
import platform.CoreBluetooth.CBCharacteristic
import platform.CoreBluetooth.CBCharacteristicPropertyNotify
import platform.CoreBluetooth.CBCharacteristicPropertyRead
import platform.CoreBluetooth.CBCharacteristicPropertyWrite
import platform.CoreBluetooth.CBCharacteristicPropertyWriteWithoutResponse
import platform.CoreBluetooth.CBCharacteristicWriteWithoutResponse
import platform.CoreBluetooth.CBMutableCharacteristic
import platform.CoreBluetooth.CBMutableService
import platform.CoreBluetooth.CBPeripheral
import platform.CoreBluetooth.CBPeripheralDelegateProtocol
import platform.CoreBluetooth.CBPeripheralManager
import platform.CoreBluetooth.CBPeripheralManagerDelegateProtocol
import platform.CoreBluetooth.CBPeripheralManagerStatePoweredOn
import platform.CoreBluetooth.CBPeripheralStateConnected
import platform.CoreBluetooth.CBService
import platform.CoreBluetooth.CBUUID
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSNumber
import platform.Foundation.NSUUID
import platform.Foundation.NSUserDefaults
import platform.Foundation.create
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.posix.memcpy
import kotlin.coroutines.resume

// -- NSData <-> ByteArray conversion extensions --

private fun NSData.toByteArray(): ByteArray {
    val size = length.toInt()
    if (size == 0) return ByteArray(0)
    val result = ByteArray(size)
    result.usePinned { pinned ->
        memcpy(pinned.addressOf(0), bytes, length)
    }
    return result
}

private fun ByteArray.toNSData(): NSData {
    if (isEmpty()) return NSData()
    return usePinned { pinned ->
        NSData.create(bytes = pinned.addressOf(0), length = size.toULong())
    }
}

// -- Peer tracking for timeout detection --

private data class TrackedPeer(
    val peripheral: CBPeripheral,
    val peripheralUUID: String,
    var centralUUID: String? = null,
    var lastSeenMillis: Long,
)

/**
 * iOS BLE transport implementation using CoreBluetooth.
 *
 * Acts as both a BLE peripheral (advertising the MeshLink GATT service)
 * and a BLE central (scanning for other MeshLink peripherals).
 */
class IosBleTransport(
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Main),
) : BleTransport {

    companion object {
        private const val TAG = "MeshLink.BLE"
        private const val PEER_TIMEOUT_MS = 30_000L
        private const val PEER_SWEEP_INTERVAL_MS = 3_000L
        private const val USER_DEFAULTS_PEER_ID_KEY = "io.meshlink.localPeerId"

        /**
         * Enable verbose BLE debug logging.
         * Set to `true` to trace scanning, advertising, GATT connections,
         * and data flow. On Apple platforms, output goes to stderr
         * and is visible in macOS Console.app / Xcode console.
         *
         * ```swift
         * IosBleTransport.companion.debugLogging = true
         * ```
         */
        var debugLogging: Boolean = false
    }

    private fun logD(msg: String) {
        if (debugLogging) println("D/$TAG: $msg")
    }

    // -- GATT UUIDs --

    private val serviceUUID = CBUUID.UUIDWithString(GattConstants.SERVICE_UUID)
    private val advertisementUUID = CBUUID.UUIDWithString(GattConstants.ADVERTISEMENT_UUID)
    private val controlWriteUUID = CBUUID.UUIDWithString(GattConstants.CONTROL_WRITE_UUID)
    private val controlNotifyUUID = CBUUID.UUIDWithString(GattConstants.CONTROL_NOTIFY_UUID)
    private val dataWriteUUID = CBUUID.UUIDWithString(GattConstants.DATA_WRITE_UUID)
    private val dataNotifyUUID = CBUUID.UUIDWithString(GattConstants.DATA_NOTIFY_UUID)

    // -- Local peer ID --

    override val localPeerId: ByteArray = loadOrGeneratePeerId()

    override var advertisementServiceData: ByteArray = ByteArray(0)

    // -- CoreBluetooth managers (initialized on start) --

    private var centralManager: CBCentralManager? = null
    private var peripheralManager: CBPeripheralManager? = null

    // -- Event flows --

    private val _advertisementEvents = MutableSharedFlow<AdvertisementEvent>(extraBufferCapacity = 64)
    override val advertisementEvents: Flow<AdvertisementEvent> = _advertisementEvents.asSharedFlow()

    private val _peerLostEvents = MutableSharedFlow<PeerLostEvent>(extraBufferCapacity = 64)
    override val peerLostEvents: Flow<PeerLostEvent> = _peerLostEvents.asSharedFlow()

    private val _incomingData = MutableSharedFlow<IncomingData>(extraBufferCapacity = 64)
    override val incomingData: Flow<IncomingData> = _incomingData.asSharedFlow()

    // -- Peer tracking --

    /** peerId → tracked peer state */
    private val knownPeers = mutableMapOf<ByteArrayKey, TrackedPeer>()
    private var lastLoggedPeerCount = 0

    /** Buffered GATT writes from central UUIDs not yet associated with a scanned peer. */
    private val pendingGattWrites = mutableMapOf<String, MutableList<ByteArray>>()
    private var peerSweepJob: Job? = null

    // -- Connection state for writing to peers --
    private val discoveredWriteCharacteristics = mutableMapOf<String, CBCharacteristic>() // peripheral UUID -> char

    // -- Peripheral manager state --

    private var peripheralManagerReady = false
    private var centralManagerReady = false
    private var gattService: CBMutableService? = null

    // -- Delegates (must be retained as strong references) --

    private val centralDelegate = CentralDelegate()
    private val peripheralMgrDelegate = PeripheralManagerDelegate()
    private val peripheralDelegates = mutableMapOf<String, PeripheralDelegate>()

    // ========================
    // BleTransport interface
    // ========================

    override suspend fun startAdvertisingAndScanning() {
        logD("startAdvertisingAndScanning() — setting up CoreBluetooth")

        // CoreBluetooth managers MUST be created on the main thread to ensure
        // delegate callbacks (centralManagerDidUpdateState, etc.) fire reliably.
        withContext(Dispatchers.Main) {
            centralManager = CBCentralManager(
                delegate = centralDelegate,
                queue = dispatch_get_main_queue(),
            )
            peripheralManager = CBPeripheralManager(
                delegate = peripheralMgrDelegate,
                queue = dispatch_get_main_queue(),
            )
            logD("Managers created — CM=${centralManager != null}, PM=${peripheralManager != null}")
        }

        startPeerSweep()
        logD("CoreBluetooth initialized — centralReady=$centralManagerReady, peripheralReady=$peripheralManagerReady")
    }

    override suspend fun stopAll() {
        logD("stopAll() — tearing down CoreBluetooth")

        peerSweepJob?.cancel()
        peerSweepJob = null

        // Fire-and-forget CoreBluetooth teardown via GCD.
        // Using dispatch_async avoids the deadlock that occurs when stop() blocks
        // the main thread with runBlocking while withContext(Dispatchers.Main)
        // waits for that same thread.
        dispatch_async(dispatch_get_main_queue()) {
            centralManager?.stopScan()
            for ((_, peer) in knownPeers.toMap()) {
                if (peer.peripheral.state == CBPeripheralStateConnected) {
                    centralManager?.cancelPeripheralConnection(peer.peripheral)
                }
            }

            peripheralManager?.stopAdvertising()
            gattService?.let { peripheralManager?.removeService(it) }
        }

        knownPeers.clear()
        pendingGattWrites.clear()
        discoveredWriteCharacteristics.clear()
        peripheralDelegates.clear()
        peripheralManagerReady = false
        centralManagerReady = false
        centralManager = null
        peripheralManager = null
    }

    override suspend fun sendToPeer(peerId: ByteArray, data: ByteArray) {
        val peer = knownPeers[peerId.toKey()]
        if (peer == null) {
            logD("sendToPeer: no peer found for ${peerId.toHex()}")
            return
        }
        val peripheral = peer.peripheral

        // Connect and discover if not already connected
        if (peripheral.state != CBPeripheralStateConnected) {
            connectAndDiscover(peripheral)
        }

        val peripheralUUID = peripheral.identifier.UUIDString
        val writeChar = discoveredWriteCharacteristics[peripheralUUID]
        if (writeChar == null) {
            logD("sendToPeer: no write characteristic for $peripheralUUID")
            return
        }

        logD("sendToPeer: writing ${data.size}B to ${peerId.toHex()}")
        peripheral.writeValue(
            data.toNSData(),
            forCharacteristic = writeChar,
            type = CBCharacteristicWriteWithoutResponse,
        )
    }

    // ========================
    // Peer ID persistence
    // ========================

    private fun loadOrGeneratePeerId(): ByteArray {
        val defaults = NSUserDefaults.standardUserDefaults
        val existing = defaults.stringForKey(USER_DEFAULTS_PEER_ID_KEY)

        if (existing != null && existing.length == 16) {
            return existing.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        }

        val uuid = NSUUID()
        val uuidUBytes = UByteArray(16)
        uuidUBytes.usePinned { pinned ->
            uuid.getUUIDBytes(pinned.addressOf(0))
        }
        val peerIdBytes = uuidUBytes.toByteArray().copyOf(8)
        val hexString = peerIdBytes.toHex()
        defaults.setObject(hexString, forKey = USER_DEFAULTS_PEER_ID_KEY)
        defaults.synchronize()

        logD("Generated new peer ID: $hexString")
        return peerIdBytes
    }

    // ========================
    // Peer sweep (timeout detection)
    // ========================

    /**
     * Immediately emit a [PeerLostEvent] if the peer was tracked.
     * Called on GATT disconnection so the upper layers learn about
     * the lost peer without waiting for the sweep timer.
     */
    private fun emitPeerLost(peripheralId: String) {
        val entry = knownPeers.entries
            .firstOrNull {
                it.value.peripheralUUID == peripheralId || it.value.centralUUID == peripheralId
            } ?: return
        knownPeers.remove(entry.key)
        logD("\uD83D\uDD34 Peer lost (GATT disconnect): ${entry.key}")
        _peerLostEvents.tryEmit(PeerLostEvent(entry.key.bytes))
    }

    private fun startPeerSweep() {
        peerSweepJob = scope.launch {
            while (isActive) {
                delay(PEER_SWEEP_INTERVAL_MS)
                sweepTimedOutPeers()
            }
        }
    }

    private fun sweepTimedOutPeers() {
        val now = io.meshlink.util.currentTimeMillis()
        // Deep copy to avoid ConcurrentModificationException — EntryRef objects
        // hold references to the backing HashMap and crash if the map is rehashed.
        val snapshot = knownPeers.toMap()
        val timedOut = snapshot.filter { (_, peer) ->
            now - peer.lastSeenMillis > PEER_TIMEOUT_MS
        }
        for ((peerKey, peer) in timedOut) {
            val elapsed = now - peer.lastSeenMillis
            logD("🔴 Peer timed out: $peerKey (last seen ${elapsed}ms ago)")
            knownPeers.remove(peerKey)
            _peerLostEvents.tryEmit(PeerLostEvent(peerKey.bytes))
        }
        val currentCount = knownPeers.size
        if (debugLogging && currentCount != lastLoggedPeerCount) {
            logD("Peer sweep: $currentCount active peers tracked")
            lastLoggedPeerCount = currentCount
        }
    }

    // ========================
    // Peripheral lookup for sendToPeer
    // ========================

    private suspend fun connectAndDiscover(peripheral: CBPeripheral) {
        val cm = centralManager ?: return
        suspendCancellableCoroutine { cont ->
            val delegate = getOrCreatePeripheralDelegate(peripheral) {
                if (cont.isActive) cont.resume(Unit)
            }
            peripheral.delegate = delegate
            cm.connectPeripheral(peripheral, options = null)
        }
    }

    private fun getOrCreatePeripheralDelegate(
        peripheral: CBPeripheral,
        onReady: (() -> Unit)? = null,
    ): PeripheralDelegate {
        val id = peripheral.identifier.UUIDString
        return peripheralDelegates.getOrPut(id) {
            PeripheralDelegate(onReady)
        }.also {
            it.onReady = onReady
        }
    }

    // ========================
    // GATT Service setup
    // ========================

    private fun setupGattService() {
        val controlWriteChar = CBMutableCharacteristic(
            type = controlWriteUUID,
            properties = CBCharacteristicPropertyWrite,
            value = null,
            permissions = 0x02u, // CBAttributePermissionsWriteable
        )

        val controlNotifyChar = CBMutableCharacteristic(
            type = controlNotifyUUID,
            properties = CBCharacteristicPropertyRead or CBCharacteristicPropertyNotify,
            value = null,
            permissions = 0x01u, // CBAttributePermissionsReadable
        )

        val dataWriteChar = CBMutableCharacteristic(
            type = dataWriteUUID,
            properties = CBCharacteristicPropertyWrite or CBCharacteristicPropertyWriteWithoutResponse,
            value = null,
            permissions = 0x02u, // CBAttributePermissionsWriteable
        )

        val dataNotifyChar = CBMutableCharacteristic(
            type = dataNotifyUUID,
            properties = CBCharacteristicPropertyRead or CBCharacteristicPropertyNotify,
            value = null,
            permissions = 0x01u, // CBAttributePermissionsReadable
        )

        val service = CBMutableService(type = serviceUUID, primary = true)
        service.setCharacteristics(
            listOf(controlWriteChar, controlNotifyChar, dataWriteChar, dataNotifyChar),
        )

        gattService = service
        logD("GATT service setup: ${serviceUUID.UUIDString} (4 characteristics)")
        peripheralManager?.addService(service)
    }

    private fun startAdvertising() {
        // Advertise with the 16-bit UUID + encode the 16-byte advertisement
        // payload as a second 128-bit UUID. Both fit in a single 25-byte ad
        // packet (flags 3B + 16-bit UUID 4B + 128-bit UUID 18B = 25B).
        val serviceUuids = mutableListOf<Any?>(advertisementUUID)
        if (advertisementServiceData.size == 16) {
            val dataUuidStr = GattConstants.payloadToUuid(advertisementServiceData)
            val dataUuid = CBUUID.UUIDWithString(dataUuidStr)
            serviceUuids.add(dataUuid)
            logD(
                "startAdvertising() — advertisementUUID={advertisementUUID.UUIDString}, " +
                    "dataUUID=$dataUuidStr"
            )
        } else {
            logD("startAdvertising() — advertisementUUID={advertisementUUID.UUIDString}")
        }

        val advData = mapOf<Any?, Any?>(
            CBAdvertisementDataServiceUUIDsKey to serviceUuids,
        )
        peripheralManager?.startAdvertising(advData)
    }

    private fun startScanning() {
        logD(
            "startScanning() — filters=[advertisementUUID:${advertisementUUID.UUIDString}, " +
                "serviceUUID:${serviceUUID.UUIDString}], allowDuplicates=true"
        )
        centralManager?.scanForPeripheralsWithServices(
            serviceUUIDs = listOf(advertisementUUID, serviceUUID),
            options = mapOf<Any?, Any?>(CBCentralManagerScanOptionAllowDuplicatesKey to true),
        )
        logD("✅ Scan started")
    }

    // ========================
    // CBCentralManagerDelegateProtocol
    // ========================

    private inner class CentralDelegate : NSObject(), CBCentralManagerDelegateProtocol {

        override fun centralManagerDidUpdateState(central: CBCentralManager) {
            val stateName = when (central.state.toInt()) {
                0 -> "unknown"
                1 -> "resetting"
                2 -> "unsupported"
                3 -> "unauthorized"
                4 -> "poweredOff"
                5 -> "poweredOn"
                else -> "state(${central.state})"
            }
            // Always log — critical for diagnosing BLE issues
            println("I/$TAG: Central manager state: $stateName")
            if (central.state == CBCentralManagerStatePoweredOn) {
                centralManagerReady = true
                startScanning()
            }
        }

        override fun centralManager(
            central: CBCentralManager,
            didDiscoverPeripheral: CBPeripheral,
            advertisementData: Map<Any?, *>,
            RSSI: NSNumber,
        ) {
            val peripheralUUID = didDiscoverPeripheral.identifier.UUIDString
            val now = io.meshlink.util.currentTimeMillis()

            val advertisementPayload = extractAdvertisementPayload(advertisementData)

            // The real peer ID is the 12-byte key hash at bytes 4-15 of the advertisement payload.
            // Ignore peers without a valid advertisement payload.
            if (advertisementPayload.size < 16) return
            val peerId = advertisementPayload.copyOfRange(4, 16)

            // Track this peer
            val peerKey = peerId.toKey()
            val existing = knownPeers[peerKey]
            if (existing != null) {
                existing.lastSeenMillis = now
            } else {
                logD(
                    "📡 NEW peer found: ${peerId.toHex()} ($peripheralUUID), " +
                        "RSSI=$RSSI, payload=${advertisementPayload.size}B"
                )
                logD("connectToDevice: $peripheralUUID")
                knownPeers[peerKey] = TrackedPeer(
                    peripheral = didDiscoverPeripheral,
                    peripheralUUID = peripheralUUID,
                    lastSeenMillis = now,
                )

                // Replay any GATT writes that arrived before this peer was scanned.
                for ((centralId, buffered) in pendingGattWrites) {
                    knownPeers[peerKey]?.centralUUID = centralId
                    logD(
                        "Replaying ${buffered.size} buffered GATT write(s)" +
                            " from $centralId for peer ${peerId.toHex()}"
                    )
                    for (msg in buffered) {
                        _incomingData.tryEmit(IncomingData(peerId, msg))
                    }
                    pendingGattWrites.remove(centralId)
                    break
                }
            }

            _advertisementEvents.tryEmit(
                AdvertisementEvent(
                    peerId = peerId,
                    advertisementPayload = advertisementPayload,
                ),
            )
        }

        override fun centralManager(
            central: CBCentralManager,
            didConnectPeripheral: CBPeripheral,
        ) {
            logD("GATT client: connected to ${didConnectPeripheral.identifier.UUIDString}")
            logD("GATT client: discovering services...")
            didConnectPeripheral.discoverServices(listOf(serviceUUID))
        }

        @ObjCSignatureOverride
        override fun centralManager(
            central: CBCentralManager,
            didFailToConnectPeripheral: CBPeripheral,
            error: NSError?,
        ) {
            logD(
                "⚠️ GATT client: connection failed: ${didFailToConnectPeripheral.identifier.UUIDString}, " +
                    "error: ${error?.localizedDescription}",
            )
        }

        @ObjCSignatureOverride
        override fun centralManager(
            central: CBCentralManager,
            didDisconnectPeripheral: CBPeripheral,
            error: NSError?,
        ) {
            val id = didDisconnectPeripheral.identifier.UUIDString
            logD("GATT client: disconnected from $id, error: ${error?.localizedDescription}")
            discoveredWriteCharacteristics.remove(id)
            emitPeerLost(id)
        }
    }

    // ========================
    // CBPeripheralManagerDelegateProtocol
    // ========================

    private inner class PeripheralManagerDelegate : NSObject(), CBPeripheralManagerDelegateProtocol {

        override fun peripheralManagerDidUpdateState(peripheral: CBPeripheralManager) {
            val stateName = when (peripheral.state.toInt()) {
                0 -> "unknown"
                1 -> "resetting"
                2 -> "unsupported"
                3 -> "unauthorized"
                4 -> "poweredOff"
                5 -> "poweredOn"
                else -> "state(${peripheral.state})"
            }
            logD("Peripheral manager state: $stateName")
            if (peripheral.state == CBPeripheralManagerStatePoweredOn) {
                peripheralManagerReady = true
                setupGattService()
            }
        }

        override fun peripheralManager(
            peripheral: CBPeripheralManager,
            didAddService: CBService,
            error: NSError?,
        ) {
            if (error != null) {
                logD("⚠️ GATT server: failed to add service: ${error.localizedDescription}")
                return
            }
            logD("GATT server: service added successfully")
            startAdvertising()
        }

        override fun peripheralManager(
            peripheral: CBPeripheralManager,
            didReceiveWriteRequests: List<*>,
        ) {
            for (request in didReceiveWriteRequests) {
                val attRequest = request as? CBATTRequest ?: continue
                val data = attRequest.value?.toByteArray() ?: continue
                val centralId = attRequest.central.identifier.UUIDString

                logD("GATT server: write from $centralId, ${data.size}B")

                // Look up the real peer ID for this central.
                var entry = knownPeers.entries
                    .firstOrNull { it.value.peripheralUUID == centralId }
                if (entry == null) {
                    entry = knownPeers.entries
                        .firstOrNull { it.value.centralUUID == centralId }
                }
                if (entry == null) {
                    // Associate with a peer that has no central UUID yet.
                    entry = knownPeers.entries
                        .firstOrNull { it.value.centralUUID == null }
                    if (entry != null) {
                        entry.value.centralUUID = centralId
                        logD("Associated central $centralId with peer ${entry.key}")
                    }
                }
                if (entry == null) {
                    // Peer not yet discovered via scan. Buffer the write
                    // and replay it once didDiscoverPeripheral registers the peer.
                    logD("Buffering GATT write from unscanned central $centralId (${data.size}B)")
                    pendingGattWrites.getOrPut(centralId) { mutableListOf() }.add(data.copyOf())
                    continue
                }

                entry.value.lastSeenMillis = io.meshlink.util.currentTimeMillis()
                _incomingData.tryEmit(
                    IncomingData(peerId = entry.key.bytes, data = data),
                )
            }

            // Respond to the first request (required for write-with-response)
            val firstRequest = didReceiveWriteRequests.firstOrNull() as? CBATTRequest
            if (firstRequest != null) {
                peripheral.respondToRequest(firstRequest, withResult = CBATTErrorSuccess)
            }
        }

        override fun peripheralManagerDidStartAdvertising(
            peripheral: CBPeripheralManager,
            error: NSError?,
        ) {
            if (error != null) {
                logD("⚠️ Advertising failed: ${error.localizedDescription}")
            } else {
                logD("✅ Advertising started successfully")
            }
        }

        @ObjCSignatureOverride
        override fun peripheralManager(
            peripheral: CBPeripheralManager,
            central: platform.CoreBluetooth.CBCentral,
            didSubscribeToCharacteristic: CBCharacteristic,
        ) {
            logD(
                "GATT server: central ${central.identifier.UUIDString}" +
                    " subscribed to ${didSubscribeToCharacteristic.UUID.UUIDString}"
            )
        }

        @ObjCSignatureOverride
        override fun peripheralManager(
            peripheral: CBPeripheralManager,
            central: platform.CoreBluetooth.CBCentral,
            didUnsubscribeFromCharacteristic: CBCharacteristic,
        ) {
            logD(
                "GATT server: central ${central.identifier.UUIDString}" +
                    " unsubscribed from ${didUnsubscribeFromCharacteristic.UUID.UUIDString}"
            )
        }
    }

    // ========================
    // CBPeripheralDelegateProtocol
    // ========================

    private inner class PeripheralDelegate(
        var onReady: (() -> Unit)? = null,
    ) : NSObject(), CBPeripheralDelegateProtocol {

        override fun peripheral(peripheral: CBPeripheral, didDiscoverServices: NSError?) {
            if (didDiscoverServices != null) {
                logD("⚠️ GATT client: service discovery failed: ${didDiscoverServices.localizedDescription}")
                onReady?.invoke()
                onReady = null
                return
            }

            val services = peripheral.services ?: emptyList<Any>()
            logD("GATT client: services discovered for ${peripheral.identifier.UUIDString} (${services.size} services)")
            for (service in services) {
                val cbService = service as? CBService ?: continue
                if (cbService.UUID == serviceUUID) {
                    peripheral.discoverCharacteristics(
                        listOf(controlWriteUUID, dataWriteUUID),
                        forService = cbService,
                    )
                }
            }
        }

        override fun peripheral(
            peripheral: CBPeripheral,
            didDiscoverCharacteristicsForService: CBService,
            error: NSError?,
        ) {
            if (error != null) {
                logD("⚠️ GATT client: characteristic discovery failed: ${error.localizedDescription}")
                onReady?.invoke()
                onReady = null
                return
            }

            val characteristics = didDiscoverCharacteristicsForService.characteristics
                ?: emptyList<Any>()
            for (characteristic in characteristics) {
                val cbChar = characteristic as? CBCharacteristic ?: continue
                if (cbChar.UUID == dataWriteUUID || cbChar.UUID == controlWriteUUID) {
                    discoveredWriteCharacteristics[peripheral.identifier.UUIDString] = cbChar
                    logD(
                        "GATT client: found write characteristic ${cbChar.UUID.UUIDString}" +
                            " on ${peripheral.identifier.UUIDString}"
                    )
                }
            }
            onReady?.invoke()
            onReady = null
        }

        @ObjCSignatureOverride
        override fun peripheral(
            peripheral: CBPeripheral,
            didWriteValueForCharacteristic: CBCharacteristic,
            error: NSError?,
        ) {
            if (error != null) {
                logD(
                    "⚠️ GATT client: write error to ${peripheral.identifier.UUIDString}:" +
                        " ${error.localizedDescription}"
                )
            }
        }

        @ObjCSignatureOverride
        override fun peripheral(
            peripheral: CBPeripheral,
            didUpdateValueForCharacteristic: CBCharacteristic,
            error: NSError?,
        ) {
            if (error != null) {
                logD(
                    "⚠️ GATT client: notification error from ${peripheral.identifier.UUIDString}:" +
                        " ${error.localizedDescription}"
                )
                return
            }

            val data = didUpdateValueForCharacteristic.value?.toByteArray() ?: return
            val peripheralUUID = peripheral.identifier.UUIDString
            val peerKey = knownPeers.entries
                .firstOrNull { it.value.peripheralUUID == peripheralUUID }?.key
                ?: return

            _incomingData.tryEmit(
                IncomingData(peerId = peerKey.bytes, data = data),
            )
        }
    }

    // ========================
    // Helpers
    // ========================

    @Suppress("UNCHECKED_CAST")
    private fun extractAdvertisementPayload(advertisementData: Map<Any?, *>): ByteArray {
        // Extract payload from the second service UUID.
        // The 16-byte advertisement payload is encoded as a 128-bit UUID
        // (see GattConstants.payloadToUuid).
        val serviceUuids = advertisementData[CBAdvertisementDataServiceUUIDsKey] as? List<*>
        if (serviceUuids != null) {
            for (uuid in serviceUuids) {
                val cbUuid = uuid as? CBUUID ?: continue
                if (!cbUuid.isEqual(serviceUUID) &&
                    !cbUuid.isEqual(advertisementUUID)
                ) {
                    // This is the data UUID — decode it back to 16 bytes
                    return try {
                        GattConstants.uuidToPayload(cbUuid.UUIDString)
                    } catch (_: Exception) {
                        ByteArray(0)
                    }
                }
            }
        }

        return ByteArray(0)
    }
}
