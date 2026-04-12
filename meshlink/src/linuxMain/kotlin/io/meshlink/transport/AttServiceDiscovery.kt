@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.meshlink.transport

import bluetooth.ATT_OP_ERROR_RESP
import bluetooth.ATT_OP_READ_BY_GROUP_REQ
import bluetooth.ATT_OP_READ_BY_GROUP_RESP
import bluetooth.ATT_OP_READ_BY_TYPE_REQ
import bluetooth.ATT_OP_READ_BY_TYPE_RESP
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.posix.read
import platform.posix.write

/**
 * ATT service and characteristic discovery over an L2CAP socket.
 *
 * Implements the two ATT requests needed to dynamically discover the
 * MeshLink GATT service handle range and its characteristic handles:
 *
 * 1. **Read By Group Type** (0x10) — finds the service's start/end handle
 *    range by matching the 128-bit service UUID.
 * 2. **Read By Type** (0x08) — enumerates characteristics within the
 *    discovered handle range and returns their value handles.
 *
 * This replaces the hardcoded `GATT_DATA_WRITE_HANDLE = 0x0004` that only
 * works when the remote GATT table has a single-service layout. With proper
 * discovery, MeshLink works regardless of how many services the remote
 * device exposes or how handles are assigned.
 *
 * @see <a href="https://www.bluetooth.com/specifications/specs/core60/">
 *   Bluetooth Core Spec Vol 3, Part F (ATT)</a>
 */
internal class AttServiceDiscovery(private val fd: Int) {

    /**
     * Discovered GATT handles for the MeshLink service.
     * `null` if [discoverMeshLinkService] has not been called or failed.
     */
    data class DiscoveredHandles(
        val serviceStartHandle: UShort,
        val serviceEndHandle: UShort,
        val dataWriteHandle: UShort,
    )

    companion object {
        /** ATT UUID type for Primary Service (0x2800). */
        private val PRIMARY_SERVICE_UUID = ubyteArrayOf(0x00u, 0x28u) // LE byte order

        /** ATT UUID type for Characteristic Declaration (0x2803). */
        private val CHARACTERISTIC_UUID = ubyteArrayOf(0x03u, 0x28u) // LE byte order

        /** MeshLink service UUID in little-endian byte order (128-bit). */
        private val MESHLINK_SERVICE_UUID_LE: ByteArray = uuidToLittleEndian(GattConstants.SERVICE_UUID)

        /** MeshLink Data Write characteristic UUID in little-endian byte order. */
        private val DATA_WRITE_UUID_LE: ByteArray = uuidToLittleEndian(GattConstants.DATA_WRITE_UUID)

        private const val ATT_READ_TIMEOUT_BYTES = 256
        private const val HANDLE_SIZE = 2

        /** Convert a UUID string (8-4-4-4-12 hex) to 16-byte little-endian array. */
        private fun uuidToLittleEndian(uuid: String): ByteArray =
            uuid.replace("-", "")
                .chunked(2)
                .map { it.toInt(16).toByte() }
                .reversed()
                .toByteArray()
    }

    /**
     * Discover the MeshLink GATT service and its Data Write characteristic
     * handle on the connected L2CAP ATT socket.
     *
     * @return discovered handles, or `null` if the MeshLink service is not
     *   found on the remote device.
     */
    fun discoverMeshLinkService(): DiscoveredHandles? {
        // Step 1: Find the service handle range via Read By Group Type
        val serviceRange = discoverServiceRange() ?: return null

        // Step 2: Find the Data Write characteristic within that range
        val writeHandle = discoverCharacteristic(
            serviceRange.first,
            serviceRange.second,
            DATA_WRITE_UUID_LE,
        ) ?: return null

        return DiscoveredHandles(
            serviceStartHandle = serviceRange.first,
            serviceEndHandle = serviceRange.second,
            dataWriteHandle = writeHandle,
        )
    }

    /**
     * ATT Read By Group Type Request (opcode 0x10).
     *
     * Searches for Primary Service (UUID 0x2800) entries and returns the
     * handle range of the first service whose UUID matches MeshLink.
     *
     * Wire format (request):
     * ```
     * [0x10][startHandle LE][endHandle LE][UUID 0x2800 LE]
     * ```
     *
     * Wire format (response):
     * ```
     * [0x11][length][startHandle LE][endHandle LE][serviceUUID (length-4 bytes)]...
     * ```
     */
    private fun discoverServiceRange(): Pair<UShort, UShort>? {
        var startHandle: UShort = 0x0001u

        while (startHandle < 0xFFFFu) {
            val req = ByteArray(5 + PRIMARY_SERVICE_UUID.size)
            req[0] = ATT_OP_READ_BY_GROUP_REQ.toByte()
            req.putUShortLE(1, startHandle)
            req.putUShortLE(3, 0xFFFFu)
            PRIMARY_SERVICE_UUID.toByteArray().copyInto(req, 5)

            val resp = attTransaction(req) ?: return null
            if (resp.isEmpty() || resp[0].toInt() and 0xFF == ATT_OP_ERROR_RESP) return null
            if (resp[0].toInt() and 0xFF != ATT_OP_READ_BY_GROUP_RESP) return null

            val entryLen = resp[1].toInt() and 0xFF
            if (entryLen < 6) return null // 2+2+2 minimum (16-bit UUID)

            var offset = 2
            while (offset + entryLen <= resp.size) {
                val groupStart = resp.getUShortLE(offset)
                val groupEnd = resp.getUShortLE(offset + HANDLE_SIZE)
                val uuid = resp.copyOfRange(offset + 2 * HANDLE_SIZE, offset + entryLen)

                if (uuid.contentEquals(MESHLINK_SERVICE_UUID_LE)) {
                    return Pair(groupStart, groupEnd)
                }

                offset += entryLen
            }

            // Advance past the last group end handle
            val lastGroupEnd = resp.getUShortLE(offset - entryLen + HANDLE_SIZE)
            if (lastGroupEnd == 0xFFFFu.toUShort()) break
            startHandle = (lastGroupEnd + 1u).toUShort()
        }

        return null
    }

    /**
     * ATT Read By Type Request (opcode 0x08).
     *
     * Searches for Characteristic Declaration (UUID 0x2803) entries within
     * [rangeStart]..[rangeEnd] and returns the value handle of the
     * characteristic whose UUID matches [targetUuidLe].
     *
     * Wire format (request):
     * ```
     * [0x08][startHandle LE][endHandle LE][UUID 0x2803 LE]
     * ```
     *
     * Wire format (response):
     * ```
     * [0x09][length][handle LE][properties][valueHandle LE][charUUID]...
     * ```
     */
    private fun discoverCharacteristic(
        rangeStart: UShort,
        rangeEnd: UShort,
        targetUuidLe: ByteArray,
    ): UShort? {
        var startHandle = rangeStart

        while (startHandle <= rangeEnd) {
            val req = ByteArray(5 + CHARACTERISTIC_UUID.size)
            req[0] = ATT_OP_READ_BY_TYPE_REQ.toByte()
            req.putUShortLE(1, startHandle)
            req.putUShortLE(3, rangeEnd)
            CHARACTERISTIC_UUID.toByteArray().copyInto(req, 5)

            val resp = attTransaction(req) ?: return null
            if (resp.isEmpty() || resp[0].toInt() and 0xFF == ATT_OP_ERROR_RESP) return null
            if (resp[0].toInt() and 0xFF != ATT_OP_READ_BY_TYPE_RESP) return null

            val entryLen = resp[1].toInt() and 0xFF
            // Each entry: [handle 2B][properties 1B][valueHandle 2B][charUUID (entryLen-5)B]
            if (entryLen < 7) return null // 2+1+2+2 minimum (16-bit char UUID)

            var offset = 2
            while (offset + entryLen <= resp.size) {
                val declHandle = resp.getUShortLE(offset)
                // properties at offset+2 (skip)
                val valueHandle = resp.getUShortLE(offset + 3)
                val charUuid = resp.copyOfRange(offset + 5, offset + entryLen)

                if (charUuid.contentEquals(targetUuidLe)) {
                    return valueHandle
                }

                offset += entryLen
                startHandle = (declHandle + 1u).toUShort()
            }

            // No more entries if we've scanned the full range
            if (startHandle > rangeEnd) break
        }

        return null
    }

    /**
     * Send an ATT request PDU and read the response. Returns the raw
     * response bytes, or `null` on I/O failure.
     */
    private fun attTransaction(request: ByteArray): ByteArray? {
        val written = request.usePinned { pinned ->
            write(fd, pinned.addressOf(0), request.size.toULong())
        }
        if (written < 0) return null

        val buf = ByteArray(ATT_READ_TIMEOUT_BYTES)
        val bytesRead = buf.usePinned { pinned ->
            read(fd, pinned.addressOf(0), buf.size.toULong())
        }
        if (bytesRead <= 0) return null

        return buf.copyOfRange(0, bytesRead.toInt())
    }
}

// Reuse the same LE byte-order helpers from WireHelpers but scoped locally
// to avoid depending on the wire package from the transport package.

private fun ByteArray.putUShortLE(offset: Int, value: UShort) {
    val v = value.toInt()
    this[offset] = v.toByte()
    this[offset + 1] = (v shr 8).toByte()
}

private fun ByteArray.getUShortLE(offset: Int): UShort =
    (
        (this[offset].toInt() and 0xFF) or
            ((this[offset + 1].toInt() and 0xFF) shl 8)
        ).toUShort()
