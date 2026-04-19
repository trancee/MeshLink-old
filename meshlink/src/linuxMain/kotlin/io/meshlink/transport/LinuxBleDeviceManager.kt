@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.meshlink.transport

import cnames.structs.sd_bus_message
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.flow.MutableSharedFlow
import sdbus.SD_BUS_TYPE_BYTE
import sdbus.sd_bus_error_free
import sdbus.sd_bus_get_property_trivial
import sdbus.sd_bus_message_append_basic
import sdbus.sd_bus_message_unref

/**
 * Tracks discovered BLE peers and performs GATT client operations.
 *
 * Maintains the [knownPeers] and [connectedDevices] maps, handles peer
 * discovery / address rotation, drives connect/disconnect, and writes to
 * remote GATT characteristics.
 */
internal class LinuxBleDeviceManager(
    private val dbus: BluezDBus,
    private val advertisementEvents: MutableSharedFlow<AdvertisementEvent>,
    private val peerLostEvents: MutableSharedFlow<PeerLostEvent>
) {

    companion object {
        private const val TAG = "LinuxBleDeviceManager"
        private const val PEER_TIMEOUT_MS = 10_000L
    }

    internal val knownPeers = mutableMapOf<String, TrackedPeer>()
    internal val connectedDevices = mutableMapOf<String, String>()

    internal data class TrackedPeer(
        val peerId: ByteArray,
        val devicePath: String,
        var lastSeenMillis: Long,
        var advertisementPayload: ByteArray
    )

    // ── Peer resolution ──────────────────────────────────────────

    fun resolveDevicePath(peerHex: String): String? {
        val direct = connectedDevices[peerHex]
        if (direct != null) return direct
        val tracked = knownPeers.values.firstOrNull { it.peerId.toHexString() == peerHex }
        if (tracked != null) return tracked.devicePath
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

    // ── Peer discovery ───────────────────────────────────────────

    fun handleDeviceDiscovered(devicePath: String, advertisementPayload: ByteArray) {
        if (advertisementPayload.size < 16) return
        val now = io.meshlink.util.currentTimeMillis()
        val peerId = advertisementPayload.copyOfRange(4, 16)
        val peerHex = peerId.toHexString()
        val existing = knownPeers[devicePath]
        if (existing != null) {
            existing.lastSeenMillis = now
            existing.advertisementPayload = advertisementPayload
        } else {
            // Handle BLE address rotation: same peer at new device path
            val staleKey = knownPeers.entries.toList().firstOrNull {
                it.value.peerId.toHexString() == peerHex && it.key != devicePath
            }?.key
            if (staleKey != null) {
                knownPeers.remove(staleKey)
                connectedDevices.remove(peerHex)
                log("Peer $peerHex rotated address: $staleKey -> $devicePath")
            } else {
                log("Peer discovered: $peerHex at $devicePath")
            }
            knownPeers[devicePath] = TrackedPeer(
                peerId = peerId,
                devicePath = devicePath,
                lastSeenMillis = now,
                advertisementPayload = advertisementPayload
            )
        }
        advertisementEvents.tryEmit(
            AdvertisementEvent(
                peerId = peerId,
                advertisementPayload = advertisementPayload
            )
        )
    }

    // ── Connect / disconnect ─────────────────────────────────────

    fun ensureDeviceConnected(peerHex: String, devicePath: String) {
        if (connectedDevices.containsKey(peerHex)) return
        if (connectDevice(devicePath)) {
            connectedDevices[peerHex] = devicePath
        } else {
            // BlueZ returns AlreadyConnected if the device is already connected
            // from a previous session or another client. Treat as success.
            connectedDevices[peerHex] = devicePath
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

    fun disconnectDevice(devicePath: String) {
        dbus.callMethodNoReply(
            BluezConstants.BLUEZ_SERVICE,
            devicePath,
            BluezConstants.DEVICE_IFACE,
            "Disconnect"
        )
    }

    fun disconnectAllPeers() {
        for ((_, devicePath) in connectedDevices) {
            disconnectDevice(devicePath)
        }
    }

    // ── GATT characteristic lookup ───────────────────────────────

    /**
     * Find a GATT characteristic by UUID under a device path.
     * Only call after ServicesResolved = true.
     */
    fun findCharacteristic(devicePath: String, uuid: String): String? {
        if (!waitForServicesResolved(devicePath)) {
            log("Services not resolved for $devicePath after timeout")
            return null
        }
        val reply = dbus.callMethod(
            BluezConstants.BLUEZ_SERVICE,
            "/",
            BluezConstants.OBJECT_MANAGER_IFACE,
            "GetManagedObjects"
        ) ?: return null
        val result = parseCharacteristicPath(reply, devicePath, uuid)
        sd_bus_message_unref(reply)
        if (result == null) {
            log("Characteristic $uuid not found under $devicePath")
        }
        return result
    }

    private fun waitForServicesResolved(devicePath: String): Boolean {
        repeat(100) {
            if (isServicesResolved(devicePath)) return true
            platform.posix.usleep(100_000u) // 100ms
        }
        return false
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
    private fun matchesCharUuid(msg: CPointer<sd_bus_message>, uuid: String): Boolean {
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

    // ── Write characteristic ─────────────────────────────────────

    fun writeCharacteristic(charPath: String, data: ByteArray) {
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
                sd_bus_message_append_basic(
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

    // ── Peer sweep ───────────────────────────────────────────────

    fun sweepTimedOutPeers() {
        val now = io.meshlink.util.currentTimeMillis()
        val timedOut = knownPeers.entries.toList().filter { (_, peer) ->
            now - peer.lastSeenMillis > PEER_TIMEOUT_MS
        }
        for ((key, peer) in timedOut) {
            knownPeers.remove(key)
            val peerHex = peer.peerId.toHexString()
            if (connectedDevices.containsKey(peerHex)) {
                disconnectDevice(peer.devicePath)
                connectedDevices.remove(peerHex)
            }
            peerLostEvents.tryEmit(PeerLostEvent(peer.peerId))
        }
    }

    fun emitLostEventsForAllPeers() {
        for ((_, peer) in knownPeers) {
            peerLostEvents.tryEmit(PeerLostEvent(peer.peerId))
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
