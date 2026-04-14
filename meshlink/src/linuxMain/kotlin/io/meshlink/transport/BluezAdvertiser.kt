@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.meshlink.transport

import cnames.structs.sd_bus_message
import cnames.structs.sd_bus_slot
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import sdbus.SD_BUS_TYPE_BYTE
import sdbus.sd_bus_add_object
import sdbus.sd_bus_error
import sdbus.sd_bus_message_append_array
import sdbus.sd_bus_message_get_interface
import sdbus.sd_bus_message_get_member
import sdbus.sd_bus_message_new_method_return
import sdbus.sd_bus_message_unref
import sdbus.sd_bus_send
import sdbus.sd_bus_slot_unref
/**
 * Registers an LE advertisement with BlueZ via D-Bus.
 *
 * Implements `org.bluez.LEAdvertisement1` on a D-Bus object, then calls
 * `LEAdvertisingManager1.RegisterAdvertisement`. Advertisement type is
 * "peripheral" (connectable) with the MeshLink UUID and service data.
 */
internal class BluezAdvertiser(private val dbus: BluezDBus) {

    companion object {
        const val ADV_PATH = "/io/meshlink/adv0"
    }

    private var serviceData: ByteArray = ByteArray(0)
    private var selfRef: StableRef<BluezAdvertiser>? = null
    private var objectSlot: CPointer<sd_bus_slot>? = null
    private var registered = false

    fun updateServiceData(data: ByteArray) {
        serviceData = data.copyOf()
    }

    fun register(adapterPath: String): Boolean {
        val bus = dbus.rawBus() ?: return false
        if (!exportObject(bus)) return false
        return registerWithManager(adapterPath)
    }

    fun unregister(adapterPath: String) {
        if (registered) {
            dbus.callMethodNoReply(
                BluezConstants.BLUEZ_SERVICE,
                adapterPath,
                BluezConstants.LE_ADV_MANAGER_IFACE,
                "UnregisterAdvertisement"
            ) { msg -> msg.appendObjectPath(ADV_PATH) }
            registered = false
        }
        objectSlot?.let { sd_bus_slot_unref(it) }
        objectSlot = null
        selfRef?.dispose()
        selfRef = null
    }

    private fun exportObject(bus: CPointer<cnames.structs.sd_bus>): Boolean {
        val ref = StableRef.create(this)
        selfRef = ref
        return memScoped {
            val slotPtr = alloc<CPointerVar<sd_bus_slot>>()
            val rc = sd_bus_add_object(
                bus,
                slotPtr.ptr,
                ADV_PATH,
                advObjectCallback,
                ref.asCPointer()
            )
            if (rc < 0) {
                ref.dispose()
                selfRef = null
                return false
            }
            objectSlot = slotPtr.value
            true
        }
    }

    private fun registerWithManager(adapterPath: String): Boolean {
        val ok = dbus.callMethodNoReply(
            BluezConstants.BLUEZ_SERVICE,
            adapterPath,
            BluezConstants.LE_ADV_MANAGER_IFACE,
            "RegisterAdvertisement"
        ) { msg ->
            msg.appendObjectPath(ADV_PATH)
            msg.openArray("{sv}")
            msg.closeContainer()
        }
        registered = ok
        if (!ok) {
            objectSlot?.let { sd_bus_slot_unref(it) }
            objectSlot = null
            selfRef?.dispose()
            selfRef = null
        }
        return ok
    }

    internal fun handleMessage(msg: CPointer<sd_bus_message>): Int {
        val iface = sd_bus_message_get_interface(msg)?.toKString() ?: return 0
        val member = sd_bus_message_get_member(msg)?.toKString() ?: return 0
        return when {
            iface == BluezConstants.PROPERTIES_IFACE && member == "GetAll" -> handleGetAll(msg)
            iface == BluezConstants.PROPERTIES_IFACE && member == "Get" -> handleGet(msg)
            iface == BluezConstants.LE_ADV_IFACE && member == "Release" -> handleRelease(msg)
            else -> 0
        }
    }

    private fun handleGetAll(call: CPointer<sd_bus_message>): Int = memScoped {
        call.readString() // requested interface
        val reply = newReply(call) ?: return 0
        reply.openArray("{sv}")
        appendTypeProp(reply)
        appendServiceUuidsProp(reply)
        if (serviceData.isNotEmpty()) {
            appendServiceDataProp(reply)
        }
        reply.closeContainer()
        sd_bus_send(dbus.rawBus(), reply, null)
        sd_bus_message_unref(reply)
        1
    }

    private fun handleGet(call: CPointer<sd_bus_message>): Int = memScoped {
        call.readString() // interface name
        val propName = call.readString() ?: return 0
        val reply = newReply(call) ?: return 0
        when (propName) {
            "Type" -> {
                reply.openVariant("s")
                reply.appendString("peripheral")
                reply.closeContainer()
            }
            "ServiceUUIDs" -> {
                reply.openVariant("as")
                reply.openArray("s")
                reply.appendString(GattConstants.ADVERTISEMENT_UUID)
                reply.closeContainer()
                reply.closeContainer()
            }
            "ServiceData" -> {
                if (serviceData.isEmpty()) {
                    sd_bus_message_unref(reply)
                    return 0
                }
                appendServiceDataVariant(reply)
            }
            else -> {
                sd_bus_message_unref(reply)
                return 0
            }
        }
        sd_bus_send(dbus.rawBus(), reply, null)
        sd_bus_message_unref(reply)
        1
    }

    private fun handleRelease(call: CPointer<sd_bus_message>): Int = memScoped {
        registered = false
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

    // ── Property builders ────────────────────────────────────────

    private fun appendTypeProp(msg: CPointer<sd_bus_message>) {
        msg.openDictEntry("sv")
        msg.appendString("Type")
        msg.openVariant("s")
        msg.appendString("peripheral")
        msg.closeContainer()
        msg.closeContainer()
    }

    private fun appendServiceUuidsProp(msg: CPointer<sd_bus_message>) {
        msg.openDictEntry("sv")
        msg.appendString("ServiceUUIDs")
        msg.openVariant("as")
        msg.openArray("s")
        msg.appendString(GattConstants.ADVERTISEMENT_UUID)
        msg.closeContainer()
        msg.closeContainer()
        msg.closeContainer()
    }

    private fun appendServiceDataProp(msg: CPointer<sd_bus_message>) {
        msg.openDictEntry("sv")
        msg.appendString("ServiceData")
        appendServiceDataVariant(msg)
        msg.closeContainer()
    }

    private fun appendServiceDataVariant(msg: CPointer<sd_bus_message>) {
        msg.openVariant("a{sv}")
        msg.openArray("{sv}")
        msg.openDictEntry("sv")
        msg.appendString(GattConstants.ADVERTISEMENT_UUID)
        msg.openVariant("ay")
        if (serviceData.isNotEmpty()) {
            serviceData.usePinned { pinned ->
                sd_bus_message_append_array(
                    msg,
                    SD_BUS_TYPE_BYTE.toByte(),
                    pinned.addressOf(0),
                    serviceData.size.toULong()
                )
            }
        }
        msg.closeContainer()
        msg.closeContainer()
        msg.closeContainer()
        msg.closeContainer()
    }
}

private val advObjectCallback = staticCFunction {
        msg: CPointer<sd_bus_message>?,
        userdata: kotlinx.cinterop.COpaquePointer?,
        _: CPointer<sd_bus_error>?
    ->
    if (msg != null && userdata != null) {
        val adv = userdata.asStableRef<BluezAdvertiser>().get()
        adv.handleMessage(msg)
    } else {
        0
    }
}
