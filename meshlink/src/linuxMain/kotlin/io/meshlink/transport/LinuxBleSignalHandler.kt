@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.meshlink.transport

import cnames.structs.sd_bus_message
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import sdbus.SD_BUS_TYPE_ARRAY
import sdbus.sd_bus_message_enter_container
import sdbus.sd_bus_message_get_path

/**
 * Subscribes to BlueZ D-Bus signals and dispatches them to [LinuxBleDeviceManager].
 *
 * Handles:
 * - `InterfacesAdded` / `InterfacesRemoved` (ObjectManager)
 * - `PropertiesChanged` on Device1 (UUID / connectivity changes)
 * - `PropertiesChanged` on Adapter1 (power state)
 */
internal class LinuxBleSignalHandler(
    private val dbus: BluezDBus,
    private val deviceManager: LinuxBleDeviceManager,
    private val peerLostEvents: MutableSharedFlow<PeerLostEvent>,
    private val adapterEnabled: MutableStateFlow<Boolean>,
    private val scope: CoroutineScope,
    private val bleRequested: () -> Boolean,
    private val onAdapterPoweredOn: suspend () -> Unit
) {

    companion object {
        private const val TAG = "LinuxBleSignalHandler"
    }

    fun subscribe(adapterPath: String?) {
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

        if (adapterPath != null) {
            dbus.matchSignal(
                BluezConstants.BLUEZ_SERVICE,
                adapterPath,
                BluezConstants.PROPERTIES_IFACE,
                "PropertiesChanged"
            ) { msg -> handleAdapterPropertiesChanged(msg) }
        }
    }

    // ── ObjectManager signals ────────────────────────────────────

    private fun handleInterfacesAdded(msg: CPointer<sd_bus_message>) {
        val objPath = msg.readObjectPath() ?: return
        if (!msg.enterArray("{sa{sv}}")) return
        var payload: ByteArray? = null
        while (msg.enterDictEntry("sa{sv}")) {
            val ifaceName = msg.readString()
            if (ifaceName == BluezConstants.DEVICE_IFACE) {
                payload = extractPayloadFromProperties(msg)
            } else {
                sdbus.sd_bus_message_skip(msg, "a{sv}")
            }
            msg.exitContainer()
        }
        msg.exitContainer()
        if (payload != null) {
            deviceManager.handleDeviceDiscovered(objPath, payload)
        }
    }

    private fun handleInterfacesRemoved(msg: CPointer<sd_bus_message>) {
        val objPath = msg.readObjectPath() ?: return
        val peer = deviceManager.knownPeers.remove(objPath) ?: return
        deviceManager.connectedDevices.remove(peer.peerId.toHexString())
        peerLostEvents.tryEmit(PeerLostEvent(peer.peerId))
    }

    // ── PropertiesChanged signals ────────────────────────────────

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
        adapterEnabled.value = powered
        if (!powered && bleRequested()) {
            log("Adapter powered off — emitting lost events")
            deviceManager.emitLostEventsForAllPeers()
        } else if (powered && bleRequested()) {
            log("Adapter powered on — restarting BLE")
            scope.launch(Dispatchers.IO) { onAdapterPoweredOn() }
        }
    }

    private fun handleDevicePropertiesChanged(msg: CPointer<sd_bus_message>) {
        val path = sd_bus_message_get_path(msg)?.toKString() ?: return
        val ifaceName = msg.readString() ?: return
        if (ifaceName != BluezConstants.DEVICE_IFACE) return
        if (!msg.enterArray("{sv}")) return
        while (msg.enterDictEntry("sv")) {
            val propName = msg.readString()
            when (propName) {
                "UUIDs" -> {
                    val payload = extractPayloadFromUuidsVariant(msg)
                    if (payload != null) {
                        deviceManager.handleDeviceDiscovered(path, payload)
                    } else {
                        sdbus.sd_bus_message_skip(msg, "v")
                    }
                }
                else -> sdbus.sd_bus_message_skip(msg, "v")
            }
            msg.exitContainer()
        }
        msg.exitContainer()
    }

    // ── Payload extraction ───────────────────────────────────────

    /**
     * Extract the advertisement payload from Device1 properties.
     *
     * The payload is encoded as a second service UUID in the `UUIDs` property
     * (see [GattConstants.payloadToUuid]). Looks for a UUID that is NOT the
     * advertisement UUID and NOT the service UUID, then decodes it.
     */
    private fun extractPayloadFromProperties(msg: CPointer<sd_bus_message>): ByteArray? {
        if (!msg.enterArray("{sv}")) return null
        var result: ByteArray? = null
        while (msg.enterDictEntry("sv")) {
            val propName = msg.readString()
            if (propName == "UUIDs") {
                result = extractPayloadFromUuidsVariant(msg)
            } else {
                sdbus.sd_bus_message_skip(msg, "v")
            }
            msg.exitContainer()
        }
        msg.exitContainer()
        return result
    }

    /**
     * Extract the payload-encoded UUID from a variant containing `as`.
     *
     * Finds the UUID that is not the advertisement or service UUID, then decodes
     * it to a 16-byte payload via [GattConstants.uuidToPayload].
     */
    private fun extractPayloadFromUuidsVariant(msg: CPointer<sd_bus_message>): ByteArray? {
        if (!msg.enterVariant()) return null
        if (sd_bus_message_enter_container(msg, SD_BUS_TYPE_ARRAY.toByte(), "s") < 0) {
            msg.exitContainer()
            return null
        }
        var payload: ByteArray? = null
        while (true) {
            val uuid = msg.readString() ?: break
            val lower = uuid.lowercase()
            if (isMeshLinkPayloadUuid(lower)) {
                try {
                    payload = GattConstants.uuidToPayload(lower)
                } catch (_: Exception) { /* not a valid payload UUID */ }
            }
        }
        msg.exitContainer() // array
        msg.exitContainer() // variant
        return payload
    }

    /** Returns true if the UUID looks like a MeshLink payload UUID (not a standard SIG or service UUID). */
    private fun isMeshLinkPayloadUuid(uuid: String): Boolean {
        if (uuid.length != 36) return false
        val advUuid = GattConstants.ADVERTISEMENT_UUID.lowercase()
        val svcUuid = GattConstants.SERVICE_UUID.lowercase()
        if (uuid == advUuid || uuid == svcUuid) return false
        if (uuid.endsWith("-0000-1000-8000-00805f9b34fb")) return false
        return true
    }

    private fun log(msg: String) {
        println("[$TAG] $msg")
    }
}

private fun ByteArray.toHexString(): String =
    joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
