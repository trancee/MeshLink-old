@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.meshlink.transport

import cnames.structs.sd_bus
import cnames.structs.sd_bus_message
import cnames.structs.sd_bus_slot
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.alloc
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import sdbus.SD_BUS_TYPE_ARRAY
import sdbus.SD_BUS_TYPE_BYTE
import sdbus.sd_bus_add_fallback
import sdbus.sd_bus_add_object_manager
import sdbus.sd_bus_error
import sdbus.sd_bus_message_enter_container
import sdbus.sd_bus_message_exit_container
import sdbus.sd_bus_message_get_interface
import sdbus.sd_bus_message_get_member
import sdbus.sd_bus_message_get_path
import sdbus.sd_bus_message_new_method_return
import sdbus.sd_bus_message_read_basic
import sdbus.sd_bus_message_unref
import sdbus.sd_bus_send
import sdbus.sd_bus_slot_unref
/**
 * Registers a GATT server application with BlueZ via D-Bus.
 *
 * Exposes the MeshLink GATT service with 4 characteristics
 * (Control Write/Notify, Data Write/Notify). BlueZ discovers our
 * service tree via `GetManagedObjects()` on the application root,
 * then routes incoming GATT writes to our `WriteValue` handler.
 */
internal class BluezGattServer(
    private val dbus: BluezDBus,
    private val onDataReceived: (peerId: ByteArray, data: ByteArray) -> Unit
) {

    companion object {
        const val APP_ROOT = "/io/meshlink/gatt"
        private const val SERVICE_PATH = "$APP_ROOT/service0"
        private const val CONTROL_WRITE_PATH = "$SERVICE_PATH/char0"
        private const val CONTROL_NOTIFY_PATH = "$SERVICE_PATH/char1"
        private const val DATA_WRITE_PATH = "$SERVICE_PATH/char2"
        private const val DATA_NOTIFY_PATH = "$SERVICE_PATH/char3"
    }

    private var selfRef: StableRef<BluezGattServer>? = null
    private var fallbackSlot: CPointer<sd_bus_slot>? = null
    private var omSlot: CPointer<sd_bus_slot>? = null
    private var registered = false

    /** Register the GATT application with BlueZ on the given adapter. */
    fun register(adapterPath: String): Boolean {
        val bus = dbus.rawBus() ?: return false
        if (!registerObjectManager(bus)) return false
        if (!registerFallbackHandler(bus)) return false
        return registerWithGattManager(adapterPath)
    }

    /** Unregister the GATT application. */
    fun unregister(adapterPath: String) {
        if (registered) {
            dbus.callMethodNoReply(
                BluezConstants.BLUEZ_SERVICE,
                adapterPath,
                BluezConstants.GATT_MANAGER_IFACE,
                "UnregisterApplication"
            ) { msg -> msg.appendObjectPath(APP_ROOT) }
            registered = false
        }
        fallbackSlot?.let { sd_bus_slot_unref(it) }
        fallbackSlot = null
        omSlot?.let { sd_bus_slot_unref(it) }
        omSlot = null
        selfRef?.dispose()
        selfRef = null
    }

    private fun registerObjectManager(bus: CPointer<sd_bus>): Boolean = memScoped {
        val slotPtr = alloc<CPointerVar<sd_bus_slot>>()
        if (sd_bus_add_object_manager(bus, slotPtr.ptr, APP_ROOT) < 0) return false
        omSlot = slotPtr.value
        true
    }

    private fun registerFallbackHandler(bus: CPointer<sd_bus>): Boolean {
        val ref = StableRef.create(this)
        selfRef = ref
        return memScoped {
            val slotPtr = alloc<CPointerVar<sd_bus_slot>>()
            val rc = sd_bus_add_fallback(
                bus,
                slotPtr.ptr,
                APP_ROOT,
                gattServerCallback,
                ref.asCPointer()
            )
            if (rc < 0) {
                ref.dispose()
                selfRef = null
                return false
            }
            fallbackSlot = slotPtr.value
            true
        }
    }

    private fun registerWithGattManager(adapterPath: String): Boolean {
        val ok = dbus.callMethodNoReply(
            BluezConstants.BLUEZ_SERVICE,
            adapterPath,
            BluezConstants.GATT_MANAGER_IFACE,
            "RegisterApplication"
        ) { msg ->
            msg.appendObjectPath(APP_ROOT)
            msg.openArray("{sv}")
            msg.closeContainer()
        }
        registered = ok
        return ok
    }

    // ── D-Bus method handling ────────────────────────────────────

    internal fun handleMessage(msg: CPointer<sd_bus_message>): Int {
        val iface = sd_bus_message_get_interface(msg)?.toKString() ?: return 0
        val member = sd_bus_message_get_member(msg)?.toKString() ?: return 0
        val path = sd_bus_message_get_path(msg)?.toKString() ?: return 0
        return dispatchMethod(msg, iface, member, path)
    }

    private fun dispatchMethod(
        msg: CPointer<sd_bus_message>,
        iface: String,
        member: String,
        path: String
    ): Int = when {
        iface == BluezConstants.OBJECT_MANAGER_IFACE && member == "GetManagedObjects" ->
            handleGetManagedObjects(msg)
        iface == BluezConstants.PROPERTIES_IFACE && member == "GetAll" ->
            handleGetAll(msg, path)
        iface == BluezConstants.PROPERTIES_IFACE && member == "Get" ->
            handleGet(msg, path)
        iface == BluezConstants.GATT_CHAR_IFACE && member == "WriteValue" ->
            handleWriteValue(msg)
        iface == BluezConstants.GATT_CHAR_IFACE && member == "ReadValue" ->
            handleReadValue(msg)
        iface == BluezConstants.GATT_CHAR_IFACE && member == "StartNotify" ->
            sendEmptyReply(msg)
        iface == BluezConstants.GATT_CHAR_IFACE && member == "StopNotify" ->
            sendEmptyReply(msg)
        else -> 0
    }

    private fun handleGetManagedObjects(call: CPointer<sd_bus_message>): Int = memScoped {
        val replyPtr = alloc<CPointerVar<sd_bus_message>>()
        if (sd_bus_message_new_method_return(call, replyPtr.ptr) < 0) return 0
        val reply = replyPtr.value ?: return 0
        reply.openArray("{oa{sa{sv}}}")
        appendServiceObject(reply)
        appendCharObject(reply, CONTROL_WRITE_PATH, GattConstants.CONTROL_WRITE_UUID, listOf("write"))
        appendCharObject(reply, CONTROL_NOTIFY_PATH, GattConstants.CONTROL_NOTIFY_UUID, listOf("notify"))
        appendCharObject(reply, DATA_WRITE_PATH, GattConstants.DATA_WRITE_UUID, listOf("write"))
        appendCharObject(reply, DATA_NOTIFY_PATH, GattConstants.DATA_NOTIFY_UUID, listOf("notify"))
        reply.closeContainer()
        sd_bus_send(dbus.rawBus(), reply, null)
        sd_bus_message_unref(reply)
        1
    }

    private fun appendServiceObject(reply: CPointer<sd_bus_message>) {
        reply.openDictEntry("oa{sa{sv}}")
        reply.appendObjectPath(SERVICE_PATH)
        reply.openArray("{sa{sv}}")
        reply.openDictEntry("sa{sv}")
        reply.appendString(BluezConstants.GATT_SERVICE_IFACE)
        reply.openArray("{sv}")
        appendStringProperty(reply, "UUID", GattConstants.SERVICE_UUID)
        appendBooleanProperty(reply, "Primary", true)
        reply.closeContainer()
        reply.closeContainer()
        reply.closeContainer()
        reply.closeContainer()
    }

    private fun appendCharObject(
        reply: CPointer<sd_bus_message>,
        path: String,
        uuid: String,
        flags: List<String>
    ) {
        reply.openDictEntry("oa{sa{sv}}")
        reply.appendObjectPath(path)
        reply.openArray("{sa{sv}}")
        reply.openDictEntry("sa{sv}")
        reply.appendString(BluezConstants.GATT_CHAR_IFACE)
        reply.openArray("{sv}")
        appendStringProperty(reply, "UUID", uuid)
        appendObjectPathProperty(reply, "Service", SERVICE_PATH)
        appendStringArrayProperty(reply, "Flags", flags)
        reply.closeContainer()
        reply.closeContainer()
        reply.closeContainer()
        reply.closeContainer()
    }

    private fun handleGetAll(
        call: CPointer<sd_bus_message>,
        path: String
    ): Int = memScoped {
        val ifaceName = call.readString() ?: return 0
        val reply = newReply(call) ?: return 0
        reply.openArray("{sv}")
        appendGetAllProperties(reply, path, ifaceName)
        reply.closeContainer()
        sd_bus_send(dbus.rawBus(), reply, null)
        sd_bus_message_unref(reply)
        1
    }

    private fun appendGetAllProperties(
        reply: CPointer<sd_bus_message>,
        path: String,
        ifaceName: String
    ) {
        when {
            path == SERVICE_PATH && ifaceName == BluezConstants.GATT_SERVICE_IFACE -> {
                appendStringProperty(reply, "UUID", GattConstants.SERVICE_UUID)
                appendBooleanProperty(reply, "Primary", true)
            }
            ifaceName == BluezConstants.GATT_CHAR_IFACE -> {
                val uuid = charUuidForPath(path) ?: return
                appendStringProperty(reply, "UUID", uuid)
                appendObjectPathProperty(reply, "Service", SERVICE_PATH)
                appendStringArrayProperty(reply, "Flags", charFlagsForPath(path))
            }
        }
    }

    private fun handleGet(
        call: CPointer<sd_bus_message>,
        path: String
    ): Int = memScoped {
        val ifaceName = call.readString() ?: return 0
        val propName = call.readString() ?: return 0
        val reply = newReply(call) ?: return 0
        val handled = appendGetProperty(reply, path, ifaceName, propName)
        if (!handled) {
            sd_bus_message_unref(reply)
            return 0
        }
        sd_bus_send(dbus.rawBus(), reply, null)
        sd_bus_message_unref(reply)
        1
    }

    private fun appendGetProperty(
        reply: CPointer<sd_bus_message>,
        path: String,
        ifaceName: String,
        propName: String
    ): Boolean {
        if (path == SERVICE_PATH && ifaceName == BluezConstants.GATT_SERVICE_IFACE) {
            return appendServiceProperty(reply, propName)
        }
        if (ifaceName == BluezConstants.GATT_CHAR_IFACE) {
            return appendCharProperty(reply, path, propName)
        }
        return false
    }

    private fun appendServiceProperty(reply: CPointer<sd_bus_message>, propName: String): Boolean {
        when (propName) {
            "UUID" -> {
                reply.openVariant("s")
                reply.appendString(GattConstants.SERVICE_UUID)
                reply.closeContainer()
            }
            "Primary" -> {
                reply.openVariant("b")
                reply.appendBoolean(true)
                reply.closeContainer()
            }
            else -> return false
        }
        return true
    }

    private fun appendCharProperty(
        reply: CPointer<sd_bus_message>,
        path: String,
        propName: String
    ): Boolean {
        when (propName) {
            "UUID" -> {
                reply.openVariant("s")
                reply.appendString(charUuidForPath(path) ?: "")
                reply.closeContainer()
            }
            "Service" -> {
                reply.openVariant("o")
                reply.appendObjectPath(SERVICE_PATH)
                reply.closeContainer()
            }
            "Flags" -> appendStringArrayVariant(reply, charFlagsForPath(path))
            else -> return false
        }
        return true
    }

    private fun handleWriteValue(call: CPointer<sd_bus_message>): Int = memScoped {
        if (sd_bus_message_enter_container(call, SD_BUS_TYPE_ARRAY.toByte(), "y") < 0) return 0
        val bytes = mutableListOf<Byte>()
        val byteVal = alloc<kotlinx.cinterop.ByteVar>()
        while (sd_bus_message_read_basic(call, SD_BUS_TYPE_BYTE.toByte(), byteVal.ptr) > 0) {
            bytes.add(byteVal.value)
        }
        sd_bus_message_exit_container(call)
        val data = bytes.toByteArray()
        val peerId = extractPeerIdFromDevice(call)
        if (data.isNotEmpty()) {
            onDataReceived(peerId ?: ByteArray(12), data)
        }
        sendEmptyReply(call)
    }

    private fun handleReadValue(call: CPointer<sd_bus_message>): Int = memScoped {
        val reply = newReply(call) ?: return 0
        reply.openArray("y")
        reply.closeContainer()
        sd_bus_send(dbus.rawBus(), reply, null)
        sd_bus_message_unref(reply)
        1
    }

    private fun sendEmptyReply(call: CPointer<sd_bus_message>): Int = memScoped {
        val reply = newReply(call) ?: return 1
        sd_bus_send(dbus.rawBus(), reply, null)
        sd_bus_message_unref(reply)
        1
    }

    private fun newReply(call: CPointer<sd_bus_message>): CPointer<sd_bus_message>? = memScoped {
        val replyPtr = alloc<CPointerVar<sd_bus_message>>()
        if (sd_bus_message_new_method_return(call, replyPtr.ptr) < 0) return null
        replyPtr.value
    }

    // ── Property helpers ─────────────────────────────────────────

    private fun appendStringProperty(
        msg: CPointer<sd_bus_message>,
        name: String,
        value: String
    ) {
        msg.openDictEntry("sv")
        msg.appendString(name)
        msg.openVariant("s")
        msg.appendString(value)
        msg.closeContainer()
        msg.closeContainer()
    }

    private fun appendBooleanProperty(
        msg: CPointer<sd_bus_message>,
        name: String,
        value: Boolean
    ) {
        msg.openDictEntry("sv")
        msg.appendString(name)
        msg.openVariant("b")
        msg.appendBoolean(value)
        msg.closeContainer()
        msg.closeContainer()
    }

    private fun appendObjectPathProperty(
        msg: CPointer<sd_bus_message>,
        name: String,
        value: String
    ) {
        msg.openDictEntry("sv")
        msg.appendString(name)
        msg.openVariant("o")
        msg.appendObjectPath(value)
        msg.closeContainer()
        msg.closeContainer()
    }

    private fun appendStringArrayProperty(
        msg: CPointer<sd_bus_message>,
        name: String,
        values: List<String>
    ) {
        msg.openDictEntry("sv")
        msg.appendString(name)
        appendStringArrayVariant(msg, values)
        msg.closeContainer()
    }

    private fun appendStringArrayVariant(
        msg: CPointer<sd_bus_message>,
        values: List<String>
    ) {
        msg.openVariant("as")
        msg.openArray("s")
        for (v in values) {
            msg.appendString(v)
        }
        msg.closeContainer()
        msg.closeContainer()
    }

    private fun charUuidForPath(path: String): String? = when (path) {
        CONTROL_WRITE_PATH -> GattConstants.CONTROL_WRITE_UUID
        CONTROL_NOTIFY_PATH -> GattConstants.CONTROL_NOTIFY_UUID
        DATA_WRITE_PATH -> GattConstants.DATA_WRITE_UUID
        DATA_NOTIFY_PATH -> GattConstants.DATA_NOTIFY_UUID
        else -> null
    }

    private fun charFlagsForPath(path: String): List<String> = when (path) {
        CONTROL_WRITE_PATH, DATA_WRITE_PATH -> listOf("write")
        CONTROL_NOTIFY_PATH, DATA_NOTIFY_PATH -> listOf("notify")
        else -> emptyList()
    }

    private fun extractPeerIdFromDevice(msg: CPointer<sd_bus_message>): ByteArray? {
        val enterOk = sd_bus_message_enter_container(
            msg,
            SD_BUS_TYPE_ARRAY.toByte(),
            "{sv}"
        ) >= 0
        if (!enterOk) return null
        var devicePath: String? = null
        while (sd_bus_message_enter_container(msg, 'e'.code.toByte(), "sv") >= 0) {
            val key = msg.readString()
            if (key == "device") {
                if (msg.enterVariant()) {
                    devicePath = msg.readObjectPath()
                    msg.exitContainer()
                }
            } else {
                sdbus.sd_bus_message_skip(msg, "v")
            }
            sd_bus_message_exit_container(msg)
        }
        sd_bus_message_exit_container(msg)
        return devicePath?.let { derivePeerIdFromDevicePath(it) }
    }
}

private val gattServerCallback = staticCFunction {
        msg: CPointer<sd_bus_message>?,
        userdata: kotlinx.cinterop.COpaquePointer?,
        _: CPointer<sd_bus_error>?
    ->
    if (msg != null && userdata != null) {
        val server = userdata.asStableRef<BluezGattServer>().get()
        server.handleMessage(msg)
    } else {
        0
    }
}

/** Derive a 12-byte peer ID from a BlueZ device object path. */
internal fun derivePeerIdFromDevicePath(path: String): ByteArray {
    val addrPart = path.substringAfterLast("/dev_", "")
    val bytes = addrPart.split("_").mapNotNull { it.toIntOrNull(16)?.toByte() }
    val peerId = ByteArray(12)
    bytes.toByteArray().copyInto(peerId, 0, 0, minOf(bytes.size, 12))
    return peerId
}
