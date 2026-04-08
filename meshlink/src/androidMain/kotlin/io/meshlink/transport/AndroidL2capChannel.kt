@file:SuppressLint("MissingPermission")

package io.meshlink.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

/**
 * Android [L2capChannel] implementation wrapping [BluetoothSocket].
 *
 * On Android 10+ (API 29), insecure L2CAP Connection-Oriented Channels
 * can be opened without BLE pairing. MeshLink encrypts at the app layer
 * (Noise XX) so BLE-level encryption is unnecessary.
 *
 * The channel reads incoming data on a background coroutine and emits
 * frames on the [incoming] flow.
 */
class AndroidL2capChannel private constructor(
    private val socket: BluetoothSocket,
    override val psm: Int,
    scope: CoroutineScope,
) : L2capChannel {

    private val _incoming = MutableSharedFlow<ByteArray>(extraBufferCapacity = 64)
    override val incoming: SharedFlow<ByteArray> = _incoming.asSharedFlow()

    override val isOpen: Boolean get() = socket.isConnected

    private var readJob: Job? = null

    init {
        readJob = scope.launch(Dispatchers.IO) {
            try {
                val inputStream = socket.inputStream
                val headerBuf = ByteArray(L2capFrameCodec.HEADER_SIZE)
                while (socket.isConnected) {
                    // Read the 4-byte frame header
                    var read = 0
                    while (read < L2capFrameCodec.HEADER_SIZE) {
                        val n = inputStream.read(
                            headerBuf,
                            read,
                            L2capFrameCodec.HEADER_SIZE - read,
                        )
                        if (n < 0) return@launch
                        read += n
                    }
                    // Parse payload length from header (3 bytes LE at offset 1)
                    val payloadLen = (headerBuf[1].toInt() and 0xFF) or
                        ((headerBuf[2].toInt() and 0xFF) shl 8) or
                        ((headerBuf[3].toInt() and 0xFF) shl 16)
                    // Read payload
                    val payload = ByteArray(payloadLen)
                    read = 0
                    while (read < payloadLen) {
                        val n = inputStream.read(payload, read, payloadLen - read)
                        if (n < 0) return@launch
                        read += n
                    }
                    _incoming.emit(payload)
                }
            } catch (_: Exception) {
                // Socket closed or I/O error — channel is done
            }
        }
    }

    override suspend fun write(data: ByteArray) {
        val frame = L2capFrameCodec.encode(L2capFrameCodec.TYPE_DATA, data)
        socket.outputStream.write(frame)
        socket.outputStream.flush()
    }

    override fun close() {
        readJob?.cancel()
        readJob = null
        try {
            socket.close()
        } catch (_: Exception) {
            // Ignore close errors
        }
    }

    companion object {
        private const val HEADER_SIZE = 4

        /** Minimum Android API level for insecure L2CAP CoC. */
        const val MIN_API_LEVEL = Build.VERSION_CODES.Q // API 29

        /** Whether the current device supports insecure L2CAP channels. */
        fun isSupported(): Boolean = Build.VERSION.SDK_INT >= MIN_API_LEVEL

        /**
         * Open an insecure L2CAP channel to the given [device] at [psm].
         * Returns the channel, or null if L2CAP is not supported.
         */
        fun connect(
            device: BluetoothDevice,
            psm: Int,
            scope: CoroutineScope,
        ): AndroidL2capChannel? {
            if (!isSupported()) return null
            return try {
                val socket = device.createInsecureL2capChannel(psm)
                socket.connect()
                AndroidL2capChannel(socket, psm, scope)
            } catch (_: Exception) {
                null
            }
        }

        /**
         * Listen for an incoming insecure L2CAP connection.
         * Returns a pair of (PSM, accepted channel), or null if not supported.
         */
        fun listen(
            serverSocket: BluetoothServerSocket,
            psm: Int,
            scope: CoroutineScope,
        ): AndroidL2capChannel? {
            if (!isSupported()) return null
            return try {
                val socket = serverSocket.accept()
                AndroidL2capChannel(socket, psm, scope)
            } catch (_: Exception) {
                null
            }
        }
    }
}
