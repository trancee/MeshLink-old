@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.meshlink.transport

import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import platform.CoreBluetooth.CBL2CAPChannel
import platform.Foundation.NSStreamStatusOpen

/**
 * iOS [L2capChannel] implementation wrapping [CBL2CAPChannel].
 *
 * CoreBluetooth provides L2CAP CoC via `CBPeripheralManager.publishL2CAPChannel`
 * (peripheral side) and `CBPeripheral.openL2CAPChannel` (central side).
 * The resulting `CBL2CAPChannel` provides input/output `NSStream` objects.
 *
 * This implementation reads incoming data on a background coroutine and
 * emits frames on the [incoming] flow.
 */
class AppleL2capChannel(
    private val channel: CBL2CAPChannel,
    override val psm: Int,
    scope: CoroutineScope,
) : L2capChannel {

    private val _incoming = MutableSharedFlow<ByteArray>(extraBufferCapacity = 64)
    override val incoming: SharedFlow<ByteArray> = _incoming.asSharedFlow()

    override val isOpen: Boolean
        get() = channel.inputStream?.streamStatus == NSStreamStatusOpen

    private var readJob: Job? = null

    init {
        channel.inputStream?.open()
        channel.outputStream?.open()
        readJob = scope.launch(Dispatchers.Default) {
            try {
                val inputStream = channel.inputStream ?: return@launch
                val headerBuf = ByteArray(L2capFrameCodec.HEADER_SIZE)
                while (isOpen) {
                    // Read 4-byte frame header
                    var read = 0
                    while (read < L2capFrameCodec.HEADER_SIZE) {
                        val n = headerBuf.usePinned { pinned ->
                            inputStream.read(
                                pinned.addressOf(read).reinterpret<UByteVar>(),
                                maxLength = (L2capFrameCodec.HEADER_SIZE - read).toULong(),
                            ).toInt()
                        }
                        if (n <= 0) return@launch
                        read += n
                    }
                    // Parse payload length
                    val payloadLen = (headerBuf[1].toInt() and 0xFF) or
                        ((headerBuf[2].toInt() and 0xFF) shl 8) or
                        ((headerBuf[3].toInt() and 0xFF) shl 16)
                    // Read payload
                    val payload = ByteArray(payloadLen)
                    read = 0
                    while (read < payloadLen) {
                        val n = payload.usePinned { pinned ->
                            inputStream.read(
                                pinned.addressOf(read).reinterpret<UByteVar>(),
                                maxLength = (payloadLen - read).toULong(),
                            ).toInt()
                        }
                        if (n <= 0) return@launch
                        read += n
                    }
                    _incoming.emit(payload)
                }
            } catch (_: Exception) {
                // Stream closed or I/O error
            }
        }
    }

    override suspend fun write(data: ByteArray) {
        val outputStream = channel.outputStream ?: return
        val frame = L2capFrameCodec.encode(L2capFrameCodec.TYPE_DATA, data)
        frame.usePinned { pinned ->
            var written = 0
            while (written < frame.size) {
                val n = outputStream.write(
                    pinned.addressOf(written).reinterpret<UByteVar>(),
                    maxLength = (frame.size - written).toULong(),
                ).toInt()
                if (n <= 0) break
                written += n
            }
        }
    }

    override fun close() {
        readJob?.cancel()
        readJob = null
        channel.inputStream?.close()
        channel.outputStream?.close()
    }

    companion object {
        private const val HEADER_SIZE = 4
    }
}
