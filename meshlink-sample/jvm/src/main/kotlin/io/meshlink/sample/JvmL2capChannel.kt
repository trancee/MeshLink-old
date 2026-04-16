package io.meshlink.sample

import io.meshlink.transport.L2capChannel
import io.meshlink.transport.L2capFrameCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle

/**
 * JVM [L2capChannel] implementation using Linux kernel BLE L2CAP sockets
 * via the Java 21 Foreign Function & Memory API (Panama FFI).
 *
 * Opens a `BTPROTO_L2CAP` socket in `SOCK_SEQPACKET` mode to the remote
 * device's BLE address at the given PSM. No BLE-level pairing is needed —
 * MeshLink encrypts at the app layer (Noise XX).
 *
 * **Linux-only.** `AF_BLUETOOTH` / `BTPROTO_L2CAP` are Linux kernel APIs.
 * On macOS/Windows, [connect] returns `null` and MeshLink falls back to GATT.
 * BlueZ's D-Bus API does not expose BLE L2CAP CoC — kernel sockets are the
 * only way to use L2CAP on Linux.
 *
 * Requires `--enable-native-access=ALL-UNNAMED` JVM flag.
 */
class JvmL2capChannel private constructor(
    private val fd: Int,
    override val psm: Int,
    scope: CoroutineScope
) : L2capChannel {

    private val _incoming = MutableSharedFlow<ByteArray>(extraBufferCapacity = 64)
    override val incoming: SharedFlow<ByteArray> = _incoming.asSharedFlow()

    @Volatile
    override var isOpen: Boolean = true
        private set

    private var readJob: Job? = null

    init {
        readJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(L2CAP_MTU)
            while (isActive && isOpen) {
                val n = Arena.ofConfined().use { arena ->
                    val seg = arena.allocate(L2CAP_MTU.toLong())
                    val bytesRead = readHandle.invoke(fd, seg, L2CAP_MTU.toLong()) as Long
                    if (bytesRead > 0) {
                        MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, 0, buf, 0, bytesRead.toInt())
                    }
                    bytesRead.toInt()
                }
                if (n <= 0) {
                    isOpen = false
                    break
                }
                try {
                    val frame = L2capFrameCodec.decode(buf.copyOfRange(0, n))
                    _incoming.emit(frame.payload)
                } catch (_: Exception) {
                    // Malformed frame — skip
                }
            }
        }
    }

    override suspend fun write(data: ByteArray) {
        if (!isOpen) return
        val frame = L2capFrameCodec.encode(L2capFrameCodec.TYPE_DATA, data)
        val written = Arena.ofConfined().use { arena ->
            val seg = arena.allocate(frame.size.toLong())
            MemorySegment.copy(frame, 0, seg, ValueLayout.JAVA_BYTE, 0, frame.size)
            writeHandle.invoke(fd, seg, frame.size.toLong()) as Long
        }
        if (written < 0) {
            isOpen = false
        }
    }

    override fun close() {
        if (!isOpen) return
        isOpen = false
        readJob?.cancel()
        readJob = null
        closeHandle.invoke(fd)
    }

    companion object {
        private const val AF_BLUETOOTH = 31
        private const val BTPROTO_L2CAP = 0
        private const val SOCK_SEQPACKET = 5
        private const val BDADDR_LE_RANDOM = 2
        private const val L2CAP_MTU = 8192

        // sockaddr_l2 layout (14 bytes):
        //   uint16_t l2_family;      // offset 0
        //   uint16_t l2_psm;         // offset 2
        //   uint8_t  l2_bdaddr[6];   // offset 4 (reverse order)
        //   uint16_t l2_cid;         // offset 10
        //   uint8_t  l2_bdaddr_type; // offset 12
        private const val SOCKADDR_L2_SIZE = 14L

        private val IS_LINUX = System.getProperty("os.name", "").lowercase().contains("linux")

        private val linker: Linker by lazy { Linker.nativeLinker() }
        private val libc: SymbolLookup by lazy { linker.defaultLookup() }

        private val socketHandle: MethodHandle by lazy {
            linker.downcallHandle(
                libc.find("socket").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)
            )
        }

        private val connectHandle: MethodHandle by lazy {
            linker.downcallHandle(
                libc.find("connect").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
            )
        }

        private val readHandle: MethodHandle by lazy {
            linker.downcallHandle(
                libc.find("read").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG)
            )
        }

        private val writeHandle: MethodHandle by lazy {
            linker.downcallHandle(
                libc.find("write").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG)
            )
        }

        private val closeHandle: MethodHandle by lazy {
            linker.downcallHandle(
                libc.find("close").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)
            )
        }

        /**
         * Connect an L2CAP CoC to the given BLE address at [psm].
         *
         * @param bdaddr BLE address string in "AA:BB:CC:DD:EE:FF" format.
         * @param addressType BLE address type (1 = LE public, 2 = LE random).
         * @param psm Protocol/Service Multiplexer from the handshake payload.
         * @param scope Coroutine scope for the read loop.
         * @return The open channel, or null if the connection failed.
         */
        fun connect(
            bdaddr: String,
            addressType: Int = BDADDR_LE_RANDOM,
            psm: Int,
            scope: CoroutineScope
        ): JvmL2capChannel? {
            if (!IS_LINUX) {
                println("[JvmL2cap] L2CAP not supported (not Linux)")
                return null
            }

            println("[JvmL2cap] Connecting to $bdaddr PSM=$psm")
            val fd = socketHandle.invoke(AF_BLUETOOTH, SOCK_SEQPACKET, BTPROTO_L2CAP) as Int
            if (fd < 0) {
                println("[JvmL2cap] socket() failed: fd=$fd")
                return null
            }

            val ok = Arena.ofConfined().use { arena ->
                val addr = arena.allocate(SOCKADDR_L2_SIZE)
                addr.set(ValueLayout.JAVA_SHORT, 0, AF_BLUETOOTH.toShort())       // l2_family
                addr.set(ValueLayout.JAVA_SHORT, 2, psm.toShort())                 // l2_psm
                writeBdaddr(addr, 4, bdaddr)                                        // l2_bdaddr
                addr.set(ValueLayout.JAVA_SHORT, 10, 0.toShort())                  // l2_cid
                addr.set(ValueLayout.JAVA_BYTE, 12, addressType.toByte())           // l2_bdaddr_type
                connectHandle.invoke(fd, addr, SOCKADDR_L2_SIZE.toInt()) as Int == 0
            }
            if (!ok) {
                println("[JvmL2cap] connect() to $bdaddr PSM=$psm failed")
                closeHandle.invoke(fd)
                return null
            }
            println("[JvmL2cap] Connected to $bdaddr PSM=$psm (fd=$fd)")
            return JvmL2capChannel(fd, psm, scope)
        }

        private fun writeBdaddr(seg: MemorySegment, offset: Long, bdaddr: String) {
            val parts = bdaddr.split(":")
            if (parts.size != 6) return
            for (i in 0 until 6) {
                // BLE addresses are stored in reverse byte order
                seg.set(ValueLayout.JAVA_BYTE, offset + (5 - i), parts[i].toInt(16).toByte())
            }
        }

        // ── Server (bind + listen + accept) ──────────────────────

        private val bindHandle: MethodHandle by lazy {
            linker.downcallHandle(
                libc.find("bind").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
            )
        }

        private val listenHandle: MethodHandle by lazy {
            linker.downcallHandle(
                libc.find("listen").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)
            )
        }

        private val acceptHandle: MethodHandle by lazy {
            linker.downcallHandle(
                libc.find("accept").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
            )
        }

        private val getsocknameHandle: MethodHandle by lazy {
            linker.downcallHandle(
                libc.find("getsockname").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
            )
        }

        /**
         * Start an L2CAP server: bind to PSM 0 (auto-assign), listen, and
         * return the assigned PSM. Returns 0 on failure or non-Linux.
         * Call [acceptConnection] to wait for an incoming connection.
         */
        fun startServer(): Pair<Int, Int>? {
            if (!IS_LINUX) {
                println("[JvmL2cap] L2CAP server not supported (not Linux)")
                return null
            }
            val fd = socketHandle.invoke(AF_BLUETOOTH, SOCK_SEQPACKET, BTPROTO_L2CAP) as Int
            if (fd < 0) {
                println("[JvmL2cap] L2CAP server socket() failed: fd=$fd")
                return null
            }

            val ok = Arena.ofConfined().use { arena ->
                val addr = arena.allocate(SOCKADDR_L2_SIZE)
                addr.set(ValueLayout.JAVA_SHORT, 0, AF_BLUETOOTH.toShort())
                addr.set(ValueLayout.JAVA_SHORT, 2, 0.toShort()) // PSM 0 = auto-assign
                // bdaddr = BDADDR_ANY (all zeros) — already zero-initialized
                addr.set(ValueLayout.JAVA_SHORT, 10, 0.toShort()) // l2_cid
                addr.set(ValueLayout.JAVA_BYTE, 12, BDADDR_LE_RANDOM.toByte())
                bindHandle.invoke(fd, addr, SOCKADDR_L2_SIZE.toInt()) as Int == 0
            }
            if (!ok) {
                println("[JvmL2cap] L2CAP server bind() failed")
                closeHandle.invoke(fd)
                return null
            }

            if ((listenHandle.invoke(fd, 1) as Int) < 0) {
                println("[JvmL2cap] L2CAP server listen() failed")
                closeHandle.invoke(fd)
                return null
            }

            // Read back the assigned PSM
            val psm = Arena.ofConfined().use { arena ->
                val addr = arena.allocate(SOCKADDR_L2_SIZE)
                val lenSeg = arena.allocate(ValueLayout.JAVA_INT)
                lenSeg.set(ValueLayout.JAVA_INT, 0, SOCKADDR_L2_SIZE.toInt())
                getsocknameHandle.invoke(fd, addr, lenSeg)
                addr.get(ValueLayout.JAVA_SHORT, 2).toInt() and 0xFFFF
            }

            if (psm <= 0) {
                println("[JvmL2cap] L2CAP server getsockname() returned PSM=$psm")
                closeHandle.invoke(fd)
                return null
            }
            println("[JvmL2cap] L2CAP server started: fd=$fd PSM=$psm")
            return Pair(fd, psm)
        }

        /**
         * Accept one incoming L2CAP connection on a server fd.
         * Blocks until a connection arrives.
         */
        fun acceptConnection(serverFd: Int, psm: Int, scope: CoroutineScope): JvmL2capChannel? {
            if (!IS_LINUX) return null
            val clientFd = Arena.ofConfined().use { arena ->
                val addr = arena.allocate(SOCKADDR_L2_SIZE)
                val lenSeg = arena.allocate(ValueLayout.JAVA_INT)
                lenSeg.set(ValueLayout.JAVA_INT, 0, SOCKADDR_L2_SIZE.toInt())
                acceptHandle.invoke(serverFd, addr, lenSeg) as Int
            }
            if (clientFd < 0) return null
            return JvmL2capChannel(clientFd, psm, scope)
        }
    }
}
