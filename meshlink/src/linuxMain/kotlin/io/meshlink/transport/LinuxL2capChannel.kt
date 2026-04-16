@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.meshlink.transport

import bluetooth.AF_BLUETOOTH
import bluetooth.BDADDR_LE_RANDOM
import bluetooth.BTPROTO_L2CAP
import bluetooth.sockaddr_l2
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import platform.posix.SOCK_SEQPACKET
import platform.posix.close
import platform.posix.connect
import platform.posix.read
import platform.posix.sockaddr
import platform.posix.socket
import platform.posix.write

/**
 * Linux [L2capChannel] implementation using kernel BLE L2CAP sockets.
 *
 * Opens a `BTPROTO_L2CAP` socket in `SOCK_SEQPACKET` mode to the remote
 * device's BLE address at the given PSM. No BLE-level pairing is needed —
 * MeshLink encrypts at the app layer (Noise XX).
 *
 * The channel reads incoming data on a background coroutine and emits
 * frames on the [incoming] flow.
 */
class LinuxL2capChannel private constructor(
    private val fd: Int,
    override val psm: Int,
    scope: CoroutineScope
) : L2capChannel {

    private val _incoming = MutableSharedFlow<ByteArray>(extraBufferCapacity = 64)
    override val incoming: SharedFlow<ByteArray> = _incoming.asSharedFlow()

    override var isOpen: Boolean = true
        private set

    private var readJob: Job? = null

    init {
        readJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(L2CAP_MTU)
            while (isActive && isOpen) {
                val n = buf.usePinned { pinned ->
                    read(fd, pinned.addressOf(0), buf.size.convert())
                }
                if (n <= 0) {
                    isOpen = false
                    break
                }
                val data = buf.copyOfRange(0, n.toInt())
                try {
                    val frame = L2capFrameCodec.decode(data)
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
        val written = frame.usePinned { pinned ->
            write(fd, pinned.addressOf(0), frame.size.convert())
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
        close(fd)
    }

    companion object {
        private const val L2CAP_MTU = 8192

        /**
         * Connect an L2CAP CoC to the given BLE address at [psm].
         *
         * @param bdaddr BLE address string in "AA:BB:CC:DD:EE:FF" format.
         * @param addressType BLE address type (0x01 = LE public, 0x02 = LE random).
         * @param psm Protocol/Service Multiplexer from the handshake payload.
         * @param scope Coroutine scope for the read loop.
         * @return The open channel, or null if the connection failed.
         */
        fun connect(
            bdaddr: String,
            addressType: Int = BDADDR_LE_RANDOM,
            psm: Int,
            scope: CoroutineScope
        ): LinuxL2capChannel? {
            val fd = socket(AF_BLUETOOTH, SOCK_SEQPACKET, BTPROTO_L2CAP)
            if (fd < 0) return null

            val ok = memScoped {
                val addr = alloc<sockaddr_l2>()
                addr.l2_family = AF_BLUETOOTH.toUShort()
                addr.l2_psm = psm.toUShort()
                addr.l2_bdaddr_type = addressType.toUByte()
                parseBdaddr(bdaddr, addr)
                connect(
                    fd,
                    addr.ptr.reinterpret<sockaddr>(),
                    sizeOf<sockaddr_l2>().convert()
                ) == 0
            }
            if (!ok) {
                close(fd)
                return null
            }
            return LinuxL2capChannel(fd, psm, scope)
        }

        private fun parseBdaddr(addr: String, dest: sockaddr_l2) {
            val parts = addr.split(":")
            if (parts.size != 6) return
            for (i in 0 until 6) {
                // BLE addresses are stored in reverse byte order in bdaddr_t
                dest.l2_bdaddr.b[5 - i] = parts[i].toInt(16).toUByte()
            }
        }

        /**
         * Start an L2CAP server: bind to PSM 0 (auto-assign), listen, and
         * return (serverFd, assignedPsm). Returns null on failure.
         */
        fun startServer(): Pair<Int, Int>? {
            val fd = socket(AF_BLUETOOTH, SOCK_SEQPACKET, BTPROTO_L2CAP)
            if (fd < 0) return null

            val ok = memScoped {
                val addr = alloc<sockaddr_l2>()
                addr.l2_family = AF_BLUETOOTH.toUShort()
                addr.l2_psm = 0u // auto-assign
                addr.l2_bdaddr_type = BDADDR_LE_RANDOM.toUByte()
                platform.posix.bind(
                    fd,
                    addr.ptr.reinterpret<sockaddr>(),
                    sizeOf<sockaddr_l2>().convert()
                ) == 0
            }
            if (!ok) {
                close(fd)
                return null
            }

            if (platform.posix.listen(fd, 1) < 0) {
                close(fd)
                return null
            }

            val psm = memScoped {
                val addr = alloc<sockaddr_l2>()
                val len = alloc<kotlinx.cinterop.UIntVar>()
                len.value = sizeOf<sockaddr_l2>().convert()
                platform.posix.getsockname(fd, addr.ptr.reinterpret<sockaddr>(), len.ptr)
                addr.l2_psm.toInt()
            }
            if (psm <= 0) {
                close(fd)
                return null
            }
            return Pair(fd, psm)
        }

        /**
         * Accept one incoming L2CAP connection on a server fd.
         * Blocks until a connection arrives.
         */
        fun acceptConnection(serverFd: Int, psm: Int, scope: CoroutineScope): LinuxL2capChannel? {
            val clientFd = memScoped {
                val addr = alloc<sockaddr_l2>()
                val len = alloc<kotlinx.cinterop.UIntVar>()
                len.value = sizeOf<sockaddr_l2>().convert()
                platform.posix.accept(serverFd, addr.ptr.reinterpret<sockaddr>(), len.ptr)
            }
            if (clientFd < 0) return null
            return LinuxL2capChannel(clientFd, psm, scope)
        }
    }
}
