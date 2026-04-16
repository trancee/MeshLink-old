package io.meshlink.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import android.util.Log
import io.meshlink.util.ByteArrayKey
import io.meshlink.util.toBytes
import io.meshlink.util.toHex
import io.meshlink.util.toKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Production Android BLE transport for MeshLink.
 *
 * Uses BLE advertising + scanning for peer discovery and a GATT server/client
 * pair for bidirectional data exchange.  Permission checks are expected to be
 * performed by [PermissionChecker] before [startAdvertisingAndScanning] is called.
 *
 * @param context Android application or service context (used for BluetoothManager
 *                and SharedPreferences access).
 */
@SuppressLint("MissingPermission")
class AndroidBleTransport(
    private val context: Context,
) : BleTransport {

    companion object {
        private const val TAG = "MeshLink.BLE"

        /**
         * Enable verbose BLE debug logging.
         * Set to `true` in debug builds to trace scanning, advertising,
         * GATT connections, and data flow. Disable for release.
         *
         * ```kotlin
         * AndroidBleTransport.debugLogging = BuildConfig.DEBUG
         * ```
         */
        var debugLogging: Boolean = false
    }

    private inline fun logD(crossinline msg: () -> String) {
        if (debugLogging) Log.d(TAG, msg())
    }

    private inline fun logW(crossinline msg: () -> String) {
        if (debugLogging) Log.w(TAG, msg())
    }

    // --- System services ---

    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter = bluetoothManager.adapter

    // --- Peer identity ---

    override val localPeerId: ByteArray = loadOrGenerateLocalPeerId()

    override var advertisementServiceData: ByteArray = ByteArray(0)

    // --- Event flows ---

    private val _advertisementEvents = MutableSharedFlow<AdvertisementEvent>(replay = 1, extraBufferCapacity = 64)
    private val _incomingData = MutableSharedFlow<IncomingData>(extraBufferCapacity = 64)
    private val _peerLostEvents = MutableSharedFlow<PeerLostEvent>(extraBufferCapacity = 64)

    override val advertisementEvents: Flow<AdvertisementEvent> = _advertisementEvents.asSharedFlow()
    override val incomingData: Flow<IncomingData> = _incomingData.asSharedFlow()
    override val peerLostEvents: Flow<PeerLostEvent> = _peerLostEvents.asSharedFlow()

    // --- GATT UUIDs ---

    private val serviceUuid = UUID.fromString(GattConstants.SERVICE_UUID)
    private val controlWriteUuid = UUID.fromString(GattConstants.CONTROL_WRITE_UUID)
    private val controlNotifyUuid = UUID.fromString(GattConstants.CONTROL_NOTIFY_UUID)
    private val dataWriteUuid = UUID.fromString(GattConstants.DATA_WRITE_UUID)
    private val dataNotifyUuid = UUID.fromString(GattConstants.DATA_NOTIFY_UUID)
    private val cccdUuid = UUID.fromString(BleConstants.CCCD_UUID)

    // --- Peer tracking ---

    private data class TrackedPeer(
        val device: BluetoothDevice,
        val address: String,
        var gattAddress: String? = null,
        var lastSeenMillis: Long,
    )

    /** peerId → tracked peer state */
    private val knownPeers = ConcurrentHashMap<ByteArrayKey, TrackedPeer>()

    // --- GATT server ---

    private var gattServer: BluetoothGattServer? = null

    // --- BLE advertiser & scanner ---

    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null

    // --- GATT client connection pool ---

    private val activeConnections = ConcurrentHashMap<String, BluetoothGatt>()

    /** Buffered GATT writes from addresses not yet associated with a scanned peer. */
    private val pendingGattWrites = ConcurrentHashMap<String, MutableList<ByteArray>>()

    /**
     * Tracks whether hardware scan filters produced at least one result.
     * If inbound GATT writes arrive from unscanned devices while hardware
     * filters are active, the scan restarts without hardware filters.
     * This handles devices where firmware UUID matching is broken (OnePlus 6,
     * some Samsung devices) without penalising devices with working filters.
     */
    private var hardwareFilterScanActive = false
    private var anyScanResultReceived = false
    private val connectionMutexes = ConcurrentHashMap<String, Mutex>()
    private val pendingWrites = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    // --- Coroutine lifecycle ---

    private var scope: CoroutineScope? = null

    // =========================================================================
    // Lifecycle
    // =========================================================================

    override suspend fun startAdvertisingAndScanning() {
        logD { "startAdvertisingAndScanning() — adapter enabled=${bluetoothAdapter?.isEnabled}" }
        val transportScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope = transportScope

        startGattServer()
        startAdvertising()
        startScanning()
        startPeerTimeoutMonitor(transportScope)
        logD { "BLE stack initialized — GATT server, advertiser, scanner all started" }
    }

    override suspend fun stopAll() {
        logD { "stopAll() — tearing down BLE stack" }
        stopScanning()
        stopAdvertising()
        stopGattServer()
        closeAllConnections()
        scope?.cancel()
        scope = null
        knownPeers.clear()
        pendingGattWrites.clear()
    }

    // =========================================================================
    // Local Peer ID (persisted across restarts via SharedPreferences)
    // =========================================================================

    private fun loadOrGenerateLocalPeerId(): ByteArray {
        val prefs = context.getSharedPreferences(
            BleConstants.PREFS_NAME,
            Context.MODE_PRIVATE,
        )
        val existing = prefs.getString(BleConstants.PREFS_KEY_LOCAL_PEER_ID, null)
        if (existing != null && existing.length == BleConstants.LOCAL_PEER_ID_LENGTH * 2) {
            return existing.toBytes()
        }
        val newId = ByteArray(BleConstants.LOCAL_PEER_ID_LENGTH)
        SecureRandom().nextBytes(newId)
        prefs.edit()
            .putString(BleConstants.PREFS_KEY_LOCAL_PEER_ID, newId.toHex())
            .apply()
        return newId
    }

    /**
     * Resolve a peer ID to the [BluetoothDevice] from the scan result.
     * Used by the L2CAP channel factory to open insecure L2CAP channels.
     * Returns null if the peer is not known.
     */
    fun resolveBluetoothDevice(peerId: ByteArray): BluetoothDevice? {
        return knownPeers[peerId.toKey()]?.device
    }

    /**
     * Start an insecure L2CAP server and return the dynamically assigned PSM.
     * Returns 0 if L2CAP is not supported (API < 29) or if the server fails to start.
     * Call this before constructing [MeshLink] to pass the PSM via `localL2capPsm`.
     */
    @SuppressLint("MissingPermission")
    fun startL2capServer(): Int {
        if (!AndroidL2capChannel.isSupported()) return 0
        return try {
            val serverSocket = bluetoothAdapter.listenUsingInsecureL2capChannel()
            l2capServerSocket = serverSocket
            val psm = serverSocket.psm
            logD { "L2CAP server started on PSM $psm" }
            psm
        } catch (e: Exception) {
            logW { "⚠️ L2CAP server failed to start: ${e.message}" }
            0
        }
    }

    /** The L2CAP server socket, or null if not started. */
    private var l2capServerSocket: android.bluetooth.BluetoothServerSocket? = null

    // =========================================================================
    // Advertising
    // =========================================================================

    private fun startAdvertising() {
        logD { "startAdvertising() entering..." }

        // Stop any prior advertising to avoid ALREADY_STARTED errors on restart
        try {
            advertiser?.stopAdvertising(advertiseCallback)
        } catch (e: Exception) {
            logW { "⚠️ stopAdvertising cleanup failed: ${e.message}" }
        }

        val adv = bluetoothAdapter.bluetoothLeAdvertiser
        if (adv == null) {
            logW { "⚠️ BLE advertiser unavailable — device may not support peripheral mode" }
            return
        }
        advertiser = adv

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(BleConstants.ADVERTISE_MODE)
            .setTxPowerLevel(BleConstants.ADVERTISE_TX_POWER)
            .setConnectable(BleConstants.ADVERTISE_CONNECTABLE)
            .build()

        val advertisementUuid = UUID.fromString(GattConstants.ADVERTISEMENT_UUID)

        // Single ad packet: 16-bit service UUID (4B) + 128-bit data UUID (18B) + flags (3B) = 25B
        // No scan response needed.
        val dataBuilder = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(advertisementUuid))
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
        if (advertisementServiceData.size == 16) {
            val dataUuid = UUID.fromString(GattConstants.payloadToUuid(advertisementServiceData))
            dataBuilder.addServiceUuid(ParcelUuid(dataUuid))
            logD {
                "startAdvertising() — advertisementUUID=$advertisementUuid, dataUuid=$dataUuid, " +
                    "mode=${BleConstants.ADVERTISE_MODE}, connectable=true"
            }
        } else {
            logD {
                "startAdvertising() — advertisementUUID=$advertisementUuid, " +
                    "mode=${BleConstants.ADVERTISE_MODE}, connectable=true"
            }
        }
        val data = dataBuilder.build()

        try {
            adv.startAdvertising(settings, data, advertiseCallback)
        } catch (e: Exception) {
            logW { "⚠️ startAdvertising() threw: ${e::class.simpleName}: ${e.message}" }
        }
    }

    private fun stopAdvertising() {
        logD { "stopAdvertising()" }
        advertiser?.stopAdvertising(advertiseCallback)
        advertiser = null
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            logD {
                val mode = when (settingsInEffect?.mode) {
                    AdvertiseSettings.ADVERTISE_MODE_LOW_POWER -> "LOW_POWER"
                    AdvertiseSettings.ADVERTISE_MODE_BALANCED -> "BALANCED"
                    AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY -> "LOW_LATENCY"
                    else -> "unknown(${settingsInEffect?.mode})"
                }
                val tx = when (settingsInEffect?.txPowerLevel) {
                    AdvertiseSettings.ADVERTISE_TX_POWER_ULTRA_LOW -> "ULTRA_LOW"
                    AdvertiseSettings.ADVERTISE_TX_POWER_LOW -> "LOW"
                    AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM -> "MEDIUM"
                    AdvertiseSettings.ADVERTISE_TX_POWER_HIGH -> "HIGH"
                    else -> "unknown(${settingsInEffect?.txPowerLevel})"
                }
                "✅ Advertising started — mode=$mode, txPower=$tx, connectable=${settingsInEffect?.isConnectable}, service=$serviceUuid"
            }
        }

        override fun onStartFailure(errorCode: Int) {
            val reason = when (errorCode) {
                ADVERTISE_FAILED_DATA_TOO_LARGE -> "DATA_TOO_LARGE"
                ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "TOO_MANY_ADVERTISERS"
                ADVERTISE_FAILED_ALREADY_STARTED -> "ALREADY_STARTED"
                ADVERTISE_FAILED_INTERNAL_ERROR -> "INTERNAL_ERROR"
                ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "FEATURE_UNSUPPORTED"
                else -> "UNKNOWN($errorCode)"
            }
            logW { "⚠️ Advertising failed: $reason (code=$errorCode)" }
        }
    }

    // =========================================================================
    // Scanning
    // =========================================================================

    private fun startScanning() {
        logD { "startScanning() entering..." }

        // Check if Location Services are enabled — required for BLE scanning on most Android devices
        val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager
        val locationEnabled = locationManager?.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) == true ||
            locationManager?.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER) == true
        if (!locationEnabled) {
            logW {
                "⚠️ Location Services are OFF — BLE scanning will not return results on most Android devices. Enable GPS/Location."
            }
        }

        // Stop any prior scan to avoid ALREADY_STARTED errors on restart
        try {
            scanner?.stopScan(scanCallback)
        } catch (e: Exception) {
            logW { "⚠️ stopScan cleanup failed: ${e.message}" }
        }

        val sc = bluetoothAdapter.bluetoothLeScanner
        if (sc == null) {
            logW { "⚠️ BLE scanner unavailable — Bluetooth may be off" }
            return
        }
        scanner = sc

        startScanWithHardwareFilters(sc)
    }

    /**
     * Start scanning with hardware UUID filters for power efficiency.
     * If hardware filters are broken (no scan results but inbound GATT
     * writes arrive), [checkScanFilterFallback] restarts without filters.
     */
    private fun startScanWithHardwareFilters(sc: android.bluetooth.le.BluetoothLeScanner) {
        val settings = ScanSettings.Builder()
            .setScanMode(BleConstants.SCAN_MODE)
            .setLegacy(false)
            .setReportDelay(BleConstants.SCAN_REPORT_DELAY_MS)
            .build()

        val advertisementUuid = UUID.fromString(GattConstants.ADVERTISEMENT_UUID)
        val filterAdvertisement = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(advertisementUuid))
            .build()
        val filterService = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(serviceUuid))
            .build()

        hardwareFilterScanActive = true
        anyScanResultReceived = false

        try {
            logD {
                "startScanning() — hardware filters=[advertisementUUID:$advertisementUuid, " +
                    "serviceUUID:$serviceUuid], mode=${BleConstants.SCAN_MODE}, legacy=false"
            }
            sc.startScan(listOf(filterAdvertisement, filterService), settings, scanCallback)
            logD { "✅ Scan started (hardware-filtered, legacy+extended)" }
        } catch (e: Exception) {
            logW { "⚠️ startScan() threw: ${e::class.simpleName}: ${e.message}" }
            return
        }

        // Fallback is triggered by checkScanFilterFallback() when inbound
        // GATT writes arrive from unscanned devices — not by a timer.
        // This avoids false fallbacks when the mesh starts with no peers nearby.
    }

    /**
     * Fallback: scan without hardware filters and filter in [handleScanResult].
     * Used when hardware UUID filters are broken on the device.
     */
    private fun startScanWithSoftwareFilters(sc: android.bluetooth.le.BluetoothLeScanner) {
        hardwareFilterScanActive = false
        try {
            sc.stopScan(scanCallback)
        } catch (_: Exception) { /* best-effort */ }

        val settings = ScanSettings.Builder()
            .setScanMode(BleConstants.SCAN_MODE)
            .setLegacy(false)
            .setReportDelay(BleConstants.SCAN_REPORT_DELAY_MS)
            .build()

        try {
            sc.startScan(emptyList(), settings, scanCallback)
            logD { "✅ Scan restarted (software-filtered)" }
        } catch (e: Exception) {
            logW { "⚠️ startScan(unfiltered) threw: ${e::class.simpleName}: ${e.message}" }
        }
    }

    /**
     * Check if hardware scan filters are broken and fall back to software
     * filtering. Called when a GATT write arrives from a device not found
     * by the scanner — the definitive signal that peers are nearby but
     * hardware filters aren't matching their advertisements.
     */
    private fun checkScanFilterFallback() {
        if (!hardwareFilterScanActive || anyScanResultReceived) return
        val sc = scanner ?: return
        logW {
            "⚠️ Inbound GATT data from unscanned peer while hardware filters active " +
                "— falling back to software filtering"
        }
        startScanWithSoftwareFilters(sc)
    }

    private fun stopScanning() {
        logD { "stopScanning()" }
        hardwareFilterScanActive = false
        anyScanResultReceived = false
        scanner?.stopScan(scanCallback)
        scanner = null
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            handleScanResult(result)
        }

        override fun onBatchScanResults(results: List<ScanResult>) {
            logD { "onBatchScanResults: ${results.size} results" }
            results.forEach { handleScanResult(it) }
        }

        override fun onScanFailed(errorCode: Int) {
            val reason = when (errorCode) {
                SCAN_FAILED_ALREADY_STARTED -> "ALREADY_STARTED"
                SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> "REGISTRATION_FAILED"
                SCAN_FAILED_INTERNAL_ERROR -> "INTERNAL_ERROR"
                SCAN_FAILED_FEATURE_UNSUPPORTED -> "FEATURE_UNSUPPORTED"
                else -> "UNKNOWN($errorCode)"
            }
            logW { "⚠️ Scan failed: $reason (code=$errorCode)" }
        }
    }

    private fun handleScanResult(result: ScanResult) {
        val device = result.device
        val address = device.address

        val scanRecord = result.scanRecord

        // Software filter: skip devices that don't advertise a MeshLink UUID.
        // Always applied regardless of hardware/software scan mode.
        val advertisementUuid = UUID.fromString(GattConstants.ADVERTISEMENT_UUID)
        val serviceUuids = scanRecord?.serviceUuids?.map { it.uuid } ?: emptyList()
        val hasMeshLinkUuid = serviceUuids.any { it == advertisementUuid || it == serviceUuid }
        if (!hasMeshLinkUuid) return

        // Mark that hardware filters are working (cancels fallback timer)
        anyScanResultReceived = true

        // Extract advertisement payload from the second service UUID.
        // The 16-byte payload is encoded as a 128-bit UUID (see GattConstants.payloadToUuid).
        // Skip the advertisement UUID and service UUID.
        val payload = serviceUuids
            .firstOrNull { it != serviceUuid && it != advertisementUuid }
            ?.let { GattConstants.uuidToPayload(it.toString()) }
            ?: ByteArray(0)

        // The real peer ID is the 12-byte key hash at bytes 4-15 of the advertisement payload.
        // Ignore scan results without a valid advertisement payload.
        if (payload.size < 16) return
        val peerId = payload.copyOfRange(4, 16)
        val peerKey = peerId.toKey()

        val existing = knownPeers[peerKey]
        if (existing != null) {
            existing.lastSeenMillis = System.currentTimeMillis()
        } else {
            knownPeers[peerKey] = TrackedPeer(
                device = device,
                address = address,
                lastSeenMillis = System.currentTimeMillis(),
            )
            val serviceUuids = scanRecord?.serviceUuids?.joinToString { it.uuid.toString() } ?: "none"
            val deviceName = scanRecord?.deviceName ?: "unknown"
            val serviceDataKeys = scanRecord?.serviceData?.keys?.joinToString { it.uuid.toString() } ?: "none"
            logD {
                "📡 NEW peer found: ${peerId.toHex()} ($address, $deviceName), RSSI=${result.rssi}, " +
                    "serviceUUIDs=[$serviceUuids], serviceDataKeys=[$serviceDataKeys], payload=${payload.size}B"
            }
        }

        // Replay any GATT writes that arrived before this peer was scanned.
        // pendingGattWrites is keyed by peer ID (from the sender prefix), so
        // the match is exact — no address guessing needed.
        val peerKeyStr = peerKey.toString()
        val buffered = pendingGattWrites.remove(peerKeyStr)
        if (buffered != null) {
            logD { "Replaying ${buffered.size} buffered GATT write(s) for peer ${peerId.toHex()}" }
            for (msg in buffered) {
                _incomingData.tryEmit(IncomingData(peerId, msg))
            }
        }

        _advertisementEvents.tryEmit(AdvertisementEvent(peerId, payload))
    }

    // =========================================================================
    // Peer Timeout Monitor
    // =========================================================================

    private var lastLoggedPeerCount = 0

    private fun startPeerTimeoutMonitor(scope: CoroutineScope) {
        scope.launch {
            while (isActive) {
                delay(BleConstants.PEER_TIMEOUT_CHECK_INTERVAL_MS)
                val now = System.currentTimeMillis()
                val timedOut = knownPeers.entries.filter { (_, peer) ->
                    now - peer.lastSeenMillis > BleConstants.PEER_LOST_TIMEOUT_MS
                }
                for ((peerKey, peer) in timedOut) {
                    logD {
                        "🔴 Peer timed out: $peerKey" +
                            " (last seen ${now - peer.lastSeenMillis}ms ago)"
                    }
                    knownPeers.remove(peerKey)
                    activeConnections.remove(peer.address)?.close()
                    _peerLostEvents.tryEmit(PeerLostEvent(peerKey.bytes))
                }
                val currentCount = knownPeers.size
                if (debugLogging && currentCount != lastLoggedPeerCount) {
                    logD { "Peer sweep: $currentCount active peers tracked" }
                    lastLoggedPeerCount = currentCount
                }
            }
        }
    }

    // =========================================================================
    // GATT Server (receives data from peers)
    // =========================================================================

    private fun startGattServer() {
        val server = try {
            bluetoothManager.openGattServer(context, gattServerCallback)
        } catch (e: SecurityException) {
            logW { "⚠️ startGattServer() — missing BLUETOOTH_CONNECT permission: ${e.message}" }
            return
        }
        if (server == null) {
            logW { "⚠️ Failed to open GATT server" }
            return
        }
        gattServer = server
        logD { "GATT server opened" }

        val service = BluetoothGattService(
            serviceUuid,
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        )

        service.addCharacteristic(
            BluetoothGattCharacteristic(
                controlWriteUuid,
                BluetoothGattCharacteristic.PROPERTY_WRITE,
                BluetoothGattCharacteristic.PERMISSION_WRITE,
            ),
        )

        service.addCharacteristic(
            BluetoothGattCharacteristic(
                controlNotifyUuid,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ,
            ).apply { addDescriptor(newCccdDescriptor()) },
        )

        service.addCharacteristic(
            BluetoothGattCharacteristic(
                dataWriteUuid,
                BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE,
            ),
        )

        service.addCharacteristic(
            BluetoothGattCharacteristic(
                dataNotifyUuid,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ,
            ).apply { addDescriptor(newCccdDescriptor()) },
        )

        server.addService(service)
        logD { "GATT service added: $serviceUuid (4 characteristics)" }
    }

    private fun newCccdDescriptor(): BluetoothGattDescriptor =
        BluetoothGattDescriptor(
            cccdUuid,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
        )

    private fun stopGattServer() {
        // Explicitly cancel each connected device to flush stale GATT
        // write buffers. Without this, buffered data from a previous
        // encrypted session may be delivered after restart, causing
        // AEAD decryption failures on the receiver (#55).
        val server = gattServer
        if (server != null) {
            try {
                val connected = bluetoothManager.getConnectedDevices(BluetoothProfile.GATT_SERVER)
                for (device in connected) {
                    server.cancelConnection(device)
                }
                server.close()
            } catch (e: SecurityException) {
                logW { "⚠️ stopGattServer() — missing permission: ${e.message}" }
                try { server.close() } catch (_: Exception) { /* best-effort */ }
            }
        }
        gattServer = null
    }

    private val gattServerCallback = object : BluetoothGattServerCallback() {

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            logD { "GATT server: connection state change device=${device.address}, status=$status, newState=$newState" }
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    // If an unknown device connects to our GATT, a MeshLink peer
                    // is nearby but wasn't found by the scanner. Trigger scan
                    // filter fallback so we can discover it via software filtering.
                    val address = device.address
                    val isKnown = knownPeers.values.any {
                        it.address == address || it.gattAddress == address
                    }
                    if (!isKnown) {
                        checkScanFilterFallback()
                    }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    val address = device.address
                    activeConnections.remove(address)?.close()
                }
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            val data = value ?: return

            logD { "GATT server: write from ${device.address}, char=${characteristic.uuid}, ${data.size}B" }

            if (responseNeeded) {
                gattServer?.sendResponse(
                    device,
                    requestId,
                    BluetoothGatt.GATT_SUCCESS,
                    offset,
                    data,
                )
            }

            when (characteristic.uuid) {
                controlWriteUuid, dataWriteUuid -> {
                    val address = device.address

                    // Every GATT write is prefixed with the sender's 12-byte peer ID
                    // (see sendToPeer). Extract it to identify the sender regardless
                    // of BLE address rotation (Android uses different RPAs for
                    // advertising vs GATT connections).
                    val unframed = GattPeerIdFraming.unframe(data)
                    if (unframed == null) {
                        logW { "GATT write too short to contain peer ID prefix: ${data.size}B" }
                        return
                    }
                    val senderPeerId = unframed.senderPeerId
                    val payload = unframed.payload
                    val peerKey = senderPeerId.toKey()

                    // Update the GATT address mapping for this peer so future
                    // lookups by address (e.g. connection state changes) work.
                    val entry = knownPeers[peerKey]
                    if (entry != null) {
                        entry.gattAddress = address
                        entry.lastSeenMillis = System.currentTimeMillis()
                    } else {
                        // Peer not yet discovered via scan. Buffer the write
                        // and replay it once handleScanResult registers the peer.
                        logD { "Buffering GATT write from unscanned peer ${senderPeerId.toHex()} at $address (${payload.size}B)" }
                        pendingGattWrites.getOrPut(peerKey.toString()) { mutableListOf() }.add(payload.copyOf())
                        checkScanFilterFallback()
                        return
                    }

                    _incomingData.tryEmit(IncomingData(senderPeerId, payload))
                }
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            if (descriptor.uuid == cccdUuid && responseNeeded) {
                gattServer?.sendResponse(
                    device,
                    requestId,
                    BluetoothGatt.GATT_SUCCESS,
                    offset,
                    value,
                )
            }
        }
    }

    // =========================================================================
    // GATT Client (sends data to peers)
    // =========================================================================

    override suspend fun sendToPeer(peerId: ByteArray, data: ByteArray) {
        val peer = knownPeers[peerId.toKey()]
            ?: throw BleTransportException("No BLE address known for peer ${peerId.toHex()}")
        val address = peer.address
        val mutex = connectionMutexes.getOrPut(address) { Mutex() }

        // Prepend our local peer ID (12 bytes) so the receiver can identify
        // the sender regardless of BLE address rotation. Android uses different
        // RPAs for advertising vs GATT connections, so the receiver can't rely
        // on the BLE address to look up the peer.
        val framed = GattPeerIdFraming.frame(GattPeerIdFraming.meshPeerId(this), data)

        mutex.withLock {
            val gatt = activeConnections[address] ?: connectToDevice(address)
            writeToDataCharacteristic(gatt, address, framed)
        }
    }

    @SuppressLint("MissingPermission")
    override suspend fun requestConnectionPriority(peerId: ByteArray, highPriority: Boolean) {
        val peer = knownPeers[peerId.toKey()] ?: return
        val gatt = activeConnections[peer.address] ?: return
        val priority = if (highPriority) {
            BluetoothGatt.CONNECTION_PRIORITY_HIGH
        } else {
            BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER
        }
        gatt.requestConnectionPriority(priority)
    }

    private suspend fun connectToDevice(address: String): BluetoothGatt {
        logD { "connectToDevice: $address" }
        val device = knownPeers.values.firstOrNull { it.address == address }?.device
            ?: bluetoothAdapter.getRemoteDevice(address)

        val servicesReady = CompletableDeferred<BluetoothGatt>()

        val callback = object : BluetoothGattCallback() {

            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                logD { "GATT client: $address state=$newState, status=$status" }
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    activeConnections.remove(address)
                    gatt.close()
                    cancelPendingWrite(address, "GATT error (status=$status)")
                    if (!servicesReady.isCompleted) {
                        servicesReady.completeExceptionally(
                            BleTransportException(
                                "GATT error connecting to $address (status=$status)",
                                errorCategory = BleError.CONNECTION_FAILED,
                            ),
                        )
                    }
                    return
                }
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        gatt.requestMtu(BleConstants.PREFERRED_MTU)
                    }
                    BluetoothProfile.STATE_DISCONNECTED -> {
                        activeConnections.remove(address)
                        gatt.close()
                        cancelPendingWrite(address, "Disconnected from $address")
                        if (!servicesReady.isCompleted) {
                            servicesReady.completeExceptionally(
                                BleTransportException("Connection lost to $address"),
                            )
                        }
                    }
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                logD { "GATT client: MTU changed to $mtu for $address (status=$status)" }
                gatt.discoverServices()
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                logD { "GATT client: services discovered for $address (status=$status)" }
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    activeConnections[address] = gatt
                    servicesReady.complete(gatt)
                } else {
                    gatt.close()
                    servicesReady.completeExceptionally(
                        BleTransportException(
                            "Service discovery failed for $address (status=$status)",
                        ),
                    )
                }
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                val deferred = pendingWrites.remove(address) ?: return
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    deferred.complete(Unit)
                } else {
                    deferred.completeExceptionally(
                        BleTransportException(
                            "Write failed to $address (status=$status)",
                            errorCategory = BleError.WRITE_FAILED,
                        ),
                    )
                }
            }
        }

        device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)

        return withTimeout(BleConstants.GATT_CONNECTION_TIMEOUT_MS) {
            servicesReady.await()
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun writeToDataCharacteristic(
        gatt: BluetoothGatt,
        address: String,
        data: ByteArray,
    ) {
        val service = gatt.getService(serviceUuid)
            ?: throw BleTransportException("MeshLink service not found on $address", errorCategory = BleError.SERVICE_NOT_FOUND)
        val characteristic = service.getCharacteristic(dataWriteUuid)
            ?: throw BleTransportException("Data write characteristic not found on $address")

        // Retry with exponential backoff: 3 attempts at 100ms, 200ms, 400ms
        // per design.md §3 (GATT write errors).
        val retryDelays = longArrayOf(100L, 200L, 400L)
        var lastException: Exception? = null

        for (attempt in 0..retryDelays.size) {
            try {
                characteristic.value = data
                // Use write-without-response for maximum cross-platform compatibility.
                // BlueZ's D-Bus GATT server has latency sending ATT Write Responses
                // via dbus-java, causing write-with-response to time out. Write-without-
                // response avoids this. MeshLink's protocol layer (SACK, delivery ACK,
                // Noise handshake) provides its own reliability guarantees.
                characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE

                if (attempt == 0) {
                    logD { "GATT client: writing ${data.size}B to $address (write-without-response)" }
                } else {
                    logD { "GATT client: retry $attempt writing ${data.size}B to $address" }
                }

                if (!gatt.writeCharacteristic(characteristic)) {
                    throw BleTransportException(
                        "Write initiation failed for $address",
                        errorCategory = BleError.WRITE_FAILED,
                    )
                }

                // Write-without-response completes immediately (fire-and-forget).
                // No need to wait for onCharacteristicWrite callback.
                return // success
            } catch (e: Exception) {
                lastException = e
                pendingWrites.remove(address)
                if (attempt < retryDelays.size) {
                    delay(retryDelays[attempt])
                }
            }
        }

        throw lastException ?: BleTransportException(
            "Write failed to $address after ${retryDelays.size + 1} attempts",
            errorCategory = BleError.WRITE_FAILED,
        )
    }

    // =========================================================================
    // Connection cleanup
    // =========================================================================

    private fun closeAllConnections() {
        activeConnections.values.forEach { it.close() }
        activeConnections.clear()
        connectionMutexes.clear()
        pendingWrites.values.forEach {
            it.completeExceptionally(BleTransportException("Transport stopped"))
        }
        pendingWrites.clear()
    }

    private fun cancelPendingWrite(address: String, reason: String) {
        pendingWrites.remove(address)?.completeExceptionally(BleTransportException(reason))
    }
}

/** Thrown when a BLE transport operation fails. */
class BleTransportException(
    message: String,
    cause: Throwable? = null,
    val errorCategory: BleError? = null,
) : Exception(message, cause)
