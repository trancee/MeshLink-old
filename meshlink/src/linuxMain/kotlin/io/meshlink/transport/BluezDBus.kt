@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.meshlink.transport

import cnames.structs.sd_bus
import cnames.structs.sd_bus_message
import cnames.structs.sd_bus_slot
import io.meshlink.util.PlatformLock
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.alloc
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import sdbus.SD_BUS_TYPE_ARRAY
import sdbus.SD_BUS_TYPE_BOOLEAN
import sdbus.SD_BUS_TYPE_OBJECT_PATH
import sdbus.SD_BUS_TYPE_STRING
import sdbus.SD_BUS_TYPE_VARIANT
import sdbus.sd_bus_add_match
import sdbus.sd_bus_call
import sdbus.sd_bus_call_async
import sdbus.sd_bus_error
import sdbus.sd_bus_error_free
import sdbus.sd_bus_flush_close_unref
import sdbus.sd_bus_message_append_basic
import sdbus.sd_bus_message_at_end
import sdbus.sd_bus_message_close_container
import sdbus.sd_bus_message_enter_container
import sdbus.sd_bus_message_exit_container
import sdbus.sd_bus_message_new_method_call
import sdbus.sd_bus_message_open_container
import sdbus.sd_bus_message_read_basic
import sdbus.sd_bus_message_unref
import sdbus.sd_bus_open_system
import sdbus.sd_bus_process
import sdbus.sd_bus_slot_unref

/**
 * Lightweight wrapper around sd-bus for BlueZ D-Bus interactions.
 *
 * Manages the system bus connection, provides typed method calls
 * and property access, and runs the sd-bus event loop in a coroutine.
 *
 * **Thread safety:** sd-bus is NOT thread-safe. All bus operations
 * (method calls, signal processing, property access) are serialised
 * via [busLock], a reentrant [PlatformLock]. The event loop yields
 * the lock between process cycles so synchronous calls can proceed.
 */
internal class BluezDBus(private val scope: CoroutineScope) {

    private var bus: CPointer<sd_bus>? = null
    private var eventLoopJob: Job? = null
    private val slots = mutableListOf<CPointer<sd_bus_slot>>()
    private val signalRefs = mutableListOf<StableRef<*>>()

    /**
     * Reentrant lock serialising all sd-bus operations.
     *
     * Must be reentrant because [sd_bus_call] internally calls
     * [sd_bus_process] which may invoke signal callbacks, and those
     * callbacks may call back into [callMethodNoReply] (e.g. the
     * GATT server sending a reply from within a WriteValue handler).
     */
    private val busLock = PlatformLock()

    fun isConnected(): Boolean = bus != null

    /**
     * Open the system D-Bus connection and start the event loop.
     * Returns `true` on success.
     */
    fun open(): Boolean {
        busLock.lock()
        try {
            if (bus != null) return true
            return memScoped {
                val busPtr = alloc<CPointerVar<sd_bus>>()
                val rc = sd_bus_open_system(busPtr.ptr)
                if (rc < 0) return false
                bus = busPtr.value
                eventLoopJob = scope.launch(Dispatchers.IO) { eventLoop() }
                true
            }
        } finally {
            busLock.unlock()
        }
    }

    /** Close the bus connection and cancel the event loop. */
    fun close() {
        eventLoopJob?.cancel()
        eventLoopJob = null
        busLock.lock()
        try {
            for (slot in slots) {
                sd_bus_slot_unref(slot)
            }
            slots.clear()
            for (ref in signalRefs) {
                ref.dispose()
            }
            signalRefs.clear()
            bus?.let { sd_bus_flush_close_unref(it) }
            bus = null
        } finally {
            busLock.unlock()
        }
    }

    /**
     * Call a D-Bus method with no arguments and return the reply message.
     * Caller must call [sd_bus_message_unref] on the returned message.
     */
    fun callMethod(
        destination: String,
        path: String,
        iface: String,
        member: String
    ): CPointer<sd_bus_message>? =
        callMethodWithBuilder(destination, path, iface, member, null)

    /**
     * Call a D-Bus method, using [builder] to append arguments to the
     * outgoing message. Returns the reply message or `null` on error.
     */
    fun callMethodWithBuilder(
        destination: String,
        path: String,
        iface: String,
        member: String,
        builder: ((CPointer<sd_bus_message>) -> Unit)?
    ): CPointer<sd_bus_message>? {
        busLock.lock()
        try {
            return memScoped {
                val b = bus ?: return null
                val msgPtr = alloc<CPointerVar<sd_bus_message>>()
                var rc = sd_bus_message_new_method_call(
                    b,
                    msgPtr.ptr,
                    destination,
                    path,
                    iface,
                    member
                )
                if (rc < 0) {
                    log("new_method_call failed: rc=$rc ($destination $iface.$member)")
                    return null
                }
                val msg = msgPtr.value ?: return null
                builder?.invoke(msg)
                val replyPtr = alloc<CPointerVar<sd_bus_message>>()
                val err = alloc<sd_bus_error>()
                rc = sd_bus_call(b, msg, 0u, err.ptr, replyPtr.ptr)
                sd_bus_message_unref(msg)
                if (rc < 0) {
                    val errName = err.name?.toKString() ?: "unknown"
                    val errMsg = err.message?.toKString() ?: ""
                    log("sd_bus_call failed: $errName: $errMsg ($destination $iface.$member)")
                    sd_bus_error_free(err.ptr)
                    if (isConnectionError(errName)) {
                        markDisconnected()
                    }
                    return null
                }
                sd_bus_error_free(err.ptr)
                replyPtr.value
            }
        } finally {
            busLock.unlock()
        }
    }

    /**
     * Call a D-Bus method, ignoring the reply.
     * Returns `true` on success.
     */
    fun callMethodNoReply(
        destination: String,
        path: String,
        iface: String,
        member: String,
        builder: ((CPointer<sd_bus_message>) -> Unit)? = null
    ): Boolean {
        busLock.lock()
        try {
            return memScoped {
                val b = bus ?: return false
                val msgPtr = alloc<CPointerVar<sd_bus_message>>()
                var rc = sd_bus_message_new_method_call(
                    b,
                    msgPtr.ptr,
                    destination,
                    path,
                    iface,
                    member
                )
                if (rc < 0) {
                    log("new_method_call failed: rc=$rc ($destination $iface.$member)")
                    return false
                }
                val msg = msgPtr.value ?: return false
                builder?.invoke(msg)
                val err = alloc<sd_bus_error>()
                rc = sd_bus_call(b, msg, 0u, err.ptr, null)
                sd_bus_message_unref(msg)
                if (rc < 0) {
                    val errName = err.name?.toKString() ?: "unknown"
                    val errMsg = err.message?.toKString() ?: ""
                    log("sd_bus_call failed: $errName: $errMsg ($destination $iface.$member)")
                    if (isConnectionError(errName)) {
                        markDisconnected()
                    }
                }
                sd_bus_error_free(err.ptr)
                rc >= 0
            }
        } finally {
            busLock.unlock()
        }
    }

    /**
     * Send a D-Bus method call without waiting for the reply.
     *
     * Uses [sd_bus_send] to queue the message and returns immediately.
     * The reply (if any) is silently discarded by the event loop.
     * Use for fire-and-forget calls like `Device1.ConnectProfile`
     * where the result arrives via property-change signals.
     */
    fun callMethodFireAndForget(
        destination: String,
        path: String,
        iface: String,
        member: String,
        builder: ((CPointer<sd_bus_message>) -> Unit)? = null
    ) {
        busLock.lock()
        try {
            memScoped {
                val b = bus ?: return
                val msgPtr = alloc<CPointerVar<sd_bus_message>>()
                val rc = sd_bus_message_new_method_call(
                    b,
                    msgPtr.ptr,
                    destination,
                    path,
                    iface,
                    member
                )
                if (rc < 0) return
                val msg = msgPtr.value ?: return
                builder?.invoke(msg)
                sdbus.sd_bus_send(b, msg, null)
                sd_bus_message_unref(msg)
            }
        } finally {
            busLock.unlock()
        }
    }

    /**
     * Call a D-Bus method that may trigger callbacks before replying.
     *
     * Sends the method call, then runs a [sd_bus_process] + [sd_bus_wait]
     * loop under the bus lock until the reply (or an error) arrives.
     * This handles the BlueZ pattern where `RegisterApplication` calls
     * `GetManagedObjects` back before sending its reply: the inline loop
     * dispatches our fallback handler for the callback, sends the reply,
     * and then receives the RegisterApplication response.
     *
     * Returns `true` on success, `false` on error.
     */
    fun callMethodWithCallbacks(
        destination: String,
        path: String,
        iface: String,
        member: String,
        builder: ((CPointer<sd_bus_message>) -> Unit)? = null
    ): Boolean {
        busLock.lock()
        try {
            return memScoped {
                val b = bus ?: return false
                val msgPtr = alloc<CPointerVar<sd_bus_message>>()
                var rc = sd_bus_message_new_method_call(
                    b,
                    msgPtr.ptr,
                    destination,
                    path,
                    iface,
                    member
                )
                if (rc < 0) {
                    log("new_method_call failed: rc=$rc ($destination $iface.$member)")
                    return false
                }
                val msg = msgPtr.value ?: return false
                builder?.invoke(msg)
                val result = alloc<IntVar>()
                result.value = -1 // pending
                val ctx = CallbackCallContext(result.ptr, destination, iface, member)
                val ref = StableRef.create(ctx)
                signalRefs.add(ref)
                val slotPtr = alloc<CPointerVar<sd_bus_slot>>()
                rc = sd_bus_call_async(
                    b,
                    slotPtr.ptr,
                    msg,
                    callbackReplyHandler,
                    ref.asCPointer(),
                    0u
                )
                sd_bus_message_unref(msg)
                if (rc < 0) {
                    log("sd_bus_call_async failed: rc=$rc ($destination $iface.$member)")
                    signalRefs.remove(ref)
                    ref.dispose()
                    return false
                }
                slotPtr.value?.let { slots.add(it) }
                // Drain pending messages before the inline loop
                var drainRc = sd_bus_process(b, null)
                while (drainRc > 0) {
                    drainRc = sd_bus_process(b, null)
                }
                if (drainRc < 0) {
                    log("Bus broken before inline loop: rc=$drainRc")
                    return false
                }
                // Inline processing loop: process + wait until reply arrives
                var iterations = 0
                while (result.value == -1 && iterations < 200) {
                    rc = sd_bus_process(b, null)
                    if (rc < 0) {
                        log("sd_bus_process error during inline loop: rc=$rc")
                        break
                    }
                    if (rc == 0) {
                        // No pending work — wait for data on the socket
                        val wr = sdbus.sd_bus_wait(b, 100_000u) // 100ms
                        if (wr < 0) {
                            log("sd_bus_wait error during inline loop: rc=$wr")
                            break
                        }
                    }
                    iterations++
                }
                if (result.value == -1) {
                    log("Timed out waiting for reply ($iface.$member)")
                    return false
                }
                val ok = result.value == 1
                if (!ok) {
                    log("$iface.$member rejected by remote")
                }
                ok
            }
        } finally {
            busLock.unlock()
        }
    }

    /** Subscribe to a D-Bus signal. */
    fun matchSignal(
        sender: String?,
        path: String?,
        iface: String,
        member: String,
        handler: (CPointer<sd_bus_message>) -> Unit
    ): Boolean {
        busLock.lock()
        try {
            return memScoped {
                val b = bus ?: return false
                val ref = StableRef.create(handler)
                signalRefs.add(ref)
                val slotPtr = alloc<CPointerVar<sd_bus_slot>>()
                val rc = sdbus.sd_bus_match_signal(
                    b,
                    slotPtr.ptr,
                    sender,
                    path,
                    iface,
                    member,
                    dbusSignalCallback,
                    ref.asCPointer()
                )
                if (rc < 0) {
                    signalRefs.remove(ref)
                    ref.dispose()
                    return false
                }
                slotPtr.value?.let { slots.add(it) }
                true
            }
        } finally {
            busLock.unlock()
        }
    }

    /** Subscribe to a raw D-Bus match rule string. */
    fun addMatch(
        matchRule: String,
        handler: (CPointer<sd_bus_message>) -> Unit
    ): Boolean {
        busLock.lock()
        try {
            return memScoped {
                val b = bus ?: return false
                val ref = StableRef.create(handler)
                signalRefs.add(ref)
                val slotPtr = alloc<CPointerVar<sd_bus_slot>>()
                val rc = sd_bus_add_match(
                    b,
                    slotPtr.ptr,
                    matchRule,
                    dbusSignalCallback,
                    ref.asCPointer()
                )
                if (rc < 0) {
                    signalRefs.remove(ref)
                    ref.dispose()
                    return false
                }
                slotPtr.value?.let { slots.add(it) }
                true
            }
        } finally {
            busLock.unlock()
        }
    }

    /** Get the raw bus pointer for advanced operations. */
    fun rawBus(): CPointer<sd_bus>? = bus

    /** Acquire the bus lock. Caller MUST call [unlockBus] in a finally block. */
    fun lockBus() = busLock.lock()

    /** Release the bus lock. */
    fun unlockBus() = busLock.unlock()

    // ── Event loop ───────────────────────────────────────────────

    /**
     * Process pending D-Bus events under the bus lock, then wait
     * for new data on the bus fd.
     *
     * Uses [sd_bus_wait] between process cycles — the standard sd-bus
     * pattern — so incoming method calls (like BlueZ's GetManagedObjects
     * callback) are dispatched promptly instead of polling every 50ms.
     *
     * The lock is released during [sd_bus_wait] so synchronous callers
     * can acquire it. [sd_bus_wait] only blocks the thread waiting on
     * the socket fd; it does not access bus state.
     */
    private suspend fun eventLoop() {
        while (scope.isActive && bus != null) {
            val more = processOnce()
            if (!more) {
                waitForBusData()
            }
        }
    }

    /**
     * Run one cycle of [sd_bus_process] under the lock.
     * Returns `true` if more events are pending (caller should loop).
     */
    private fun processOnce(): Boolean {
        busLock.lock()
        try {
            val b = bus ?: return false
            val r = sd_bus_process(b, null)
            if (r < 0) {
                log("sd_bus_process error: rc=$r")
            }
            return r > 0
        } finally {
            busLock.unlock()
        }
    }

    /**
     * Wait for data on the bus fd without holding the bus lock.
     *
     * [sdbus.sd_bus_wait] blocks on the socket fd (via `ppoll`) until
     * data is available or the timeout expires. It does NOT access bus
     * state, so it is safe to call without the lock — and we MUST
     * release the lock so synchronous callers can proceed.
     *
     * Falls back to coroutine [delay] if the bus is disconnected.
     */
    private suspend fun waitForBusData() {
        val b = bus ?: run {
            delay(50)
            return
        }
        val r = sdbus.sd_bus_wait(b, 100_000u) // 100ms max
        if (r < 0) {
            delay(50)
        }
    }

    companion object {
        private const val TAG = "BluezDBus"

        private val connectionErrors = setOf(
            "org.freedesktop.DBus.Error.Disconnected",
            "System.Error.ENOTCONN",
            "System.Error.ECONNRESET"
        )
    }

    private fun isConnectionError(errName: String): Boolean =
        connectionErrors.any { errName.contains(it) }

    private fun markDisconnected() {
        log("Bus connection lost — marking as disconnected")
        bus = null
    }

    private fun log(msg: String) {
        println("[$TAG] $msg")
    }
}

/** Context for an inline callback call, using a shared IntVar for the result. */
private class CallbackCallContext(
    val resultPtr: CPointer<IntVar>,
    val destination: String,
    val iface: String,
    val member: String
)

/** Static callback for inline callback call replies. Sets the result IntVar. */
private val callbackReplyHandler = staticCFunction {
        msg: CPointer<sd_bus_message>?,
        userdata: kotlinx.cinterop.COpaquePointer?,
        _: CPointer<sd_bus_error>?
    ->
    if (userdata != null) {
        val ctx = userdata.asStableRef<CallbackCallContext>().get()
        if (msg == null) {
            ctx.resultPtr.pointed.value = 0
        } else {
            val isError = sdbus.sd_bus_message_is_method_error(msg, null) > 0
            if (isError) {
                val errInfo = sdbus.sd_bus_message_get_error(msg)
                val name = errInfo?.pointed?.name?.toKString() ?: "unknown"
                val errMsg = errInfo?.pointed?.message?.toKString() ?: ""
                println("[BluezDBus] $name: $errMsg (${ctx.iface}.${ctx.member})")
                ctx.resultPtr.pointed.value = 0
            } else {
                ctx.resultPtr.pointed.value = 1
            }
        }
    }
    0
}

/** Static callback that dispatches D-Bus signals to Kotlin lambdas via StableRef. */
private val dbusSignalCallback = staticCFunction {
        msg: CPointer<sd_bus_message>?,
        userdata: kotlinx.cinterop.COpaquePointer?,
        _: CPointer<sd_bus_error>?
    ->
    if (msg != null && userdata != null) {
        @Suppress("UNCHECKED_CAST")
        val handler = userdata.asStableRef<(CPointer<sd_bus_message>) -> Unit>().get()
        handler(msg)
    }
    0
}

// ── Message reading helpers ──────────────────────────────────────

/** Read a string from the current position in a D-Bus message. */
internal fun CPointer<sd_bus_message>.readString(): String? = memScoped {
    val strPtr = alloc<CPointerVar<ByteVar>>()
    val rc = sd_bus_message_read_basic(this@readString, SD_BUS_TYPE_STRING.toByte(), strPtr.ptr)
    if (rc < 0) null else strPtr.value?.toKString()
}

/** Read an object path from the current position in a D-Bus message. */
internal fun CPointer<sd_bus_message>.readObjectPath(): String? = memScoped {
    val strPtr = alloc<CPointerVar<ByteVar>>()
    val rc = sd_bus_message_read_basic(
        this@readObjectPath,
        SD_BUS_TYPE_OBJECT_PATH.toByte(),
        strPtr.ptr
    )
    if (rc < 0) null else strPtr.value?.toKString()
}

/** Read a boolean from the current position in a D-Bus message. */
internal fun CPointer<sd_bus_message>.readBoolean(): Boolean? = memScoped {
    val intVal = alloc<IntVar>()
    val rc = sd_bus_message_read_basic(this@readBoolean, SD_BUS_TYPE_BOOLEAN.toByte(), intVal.ptr)
    if (rc < 0) null else intVal.value != 0
}

/** Enter a variant container. */
internal fun CPointer<sd_bus_message>.enterVariant(): Boolean {
    val rc = sd_bus_message_enter_container(this, SD_BUS_TYPE_VARIANT.toByte(), null)
    return rc >= 0
}

/** Exit the current container. */
internal fun CPointer<sd_bus_message>.exitContainer(): Boolean {
    val rc = sd_bus_message_exit_container(this)
    return rc >= 0
}

/** Enter an array container. */
internal fun CPointer<sd_bus_message>.enterArray(contents: String): Boolean {
    val rc = sd_bus_message_enter_container(this, SD_BUS_TYPE_ARRAY.toByte(), contents)
    return rc >= 0
}

/** Enter a dict entry container (sd-bus uses type code 'e', not '{'). */
internal fun CPointer<sd_bus_message>.enterDictEntry(contents: String): Boolean {
    val rc = sd_bus_message_enter_container(this, 'e'.code.toByte(), contents)
    return rc >= 0
}

/** Check if the message has reached the end of the current container. */
internal fun CPointer<sd_bus_message>.atEnd(): Boolean {
    return sd_bus_message_at_end(this, 0) > 0
}

// ── Message writing helpers ──────────────────────────────────────

/**
 * Append a string value to a D-Bus message.
 *
 * `sd_bus_message_append_basic` for type 's' expects `const char *p`
 * (a direct pointer to the NUL-terminated string data) on systemd v252+.
 */
internal fun CPointer<sd_bus_message>.appendString(value: String) = memScoped {
    sd_bus_message_append_basic(this@appendString, SD_BUS_TYPE_STRING.toByte(), value.cstr.ptr)
}

/**
 * Append an object path to a D-Bus message.
 * Same `const char *` convention as [appendString].
 */
internal fun CPointer<sd_bus_message>.appendObjectPath(value: String) = memScoped {
    sd_bus_message_append_basic(
        this@appendObjectPath,
        SD_BUS_TYPE_OBJECT_PATH.toByte(),
        value.cstr.ptr
    )
}

/** Append a boolean to a D-Bus message (`const int *p` — pointer to 0 or 1). */
internal fun CPointer<sd_bus_message>.appendBoolean(value: Boolean) = memScoped {
    val intVal = alloc<IntVar>()
    intVal.value = if (value) 1 else 0
    sd_bus_message_append_basic(this@appendBoolean, SD_BUS_TYPE_BOOLEAN.toByte(), intVal.ptr)
}

/** Open an array container. */
internal fun CPointer<sd_bus_message>.openArray(contents: String) {
    sd_bus_message_open_container(this, SD_BUS_TYPE_ARRAY.toByte(), contents)
}

/** Open a variant container. */
internal fun CPointer<sd_bus_message>.openVariant(contents: String) {
    sd_bus_message_open_container(this, SD_BUS_TYPE_VARIANT.toByte(), contents)
}

/** Open a dict entry container (sd-bus uses type code 'e', not '{'). */
internal fun CPointer<sd_bus_message>.openDictEntry(contents: String) {
    sd_bus_message_open_container(this, 'e'.code.toByte(), contents)
}

/** Open a struct container. */
internal fun CPointer<sd_bus_message>.openStruct(contents: String) {
    sd_bus_message_open_container(this, 'r'.code.toByte(), contents)
}

/** Close the current container. */
internal fun CPointer<sd_bus_message>.closeContainer() {
    sd_bus_message_close_container(this)
}

// ── BlueZ constants ──────────────────────────────────────────────

internal object BluezConstants {
    const val BLUEZ_SERVICE = "org.bluez"
    const val ADAPTER_IFACE = "org.bluez.Adapter1"
    const val DEVICE_IFACE = "org.bluez.Device1"
    const val GATT_MANAGER_IFACE = "org.bluez.GattManager1"
    const val GATT_SERVICE_IFACE = "org.bluez.GattService1"
    const val GATT_CHAR_IFACE = "org.bluez.GattCharacteristic1"
    const val LE_ADV_MANAGER_IFACE = "org.bluez.LEAdvertisingManager1"
    const val LE_ADV_IFACE = "org.bluez.LEAdvertisement1"
    const val OBJECT_MANAGER_IFACE = "org.freedesktop.DBus.ObjectManager"
    const val PROPERTIES_IFACE = "org.freedesktop.DBus.Properties"
}
