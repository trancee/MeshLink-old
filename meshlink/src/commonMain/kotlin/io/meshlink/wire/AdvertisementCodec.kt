package io.meshlink.wire

/**
 * 16-byte BLE advertisement service-data codec.
 *
 * ```
 * Byte 0:      [4 bits: version major][4 bits: power mode]
 * Byte 1:      [8 bits: version minor]
 * Byte 2:      [8 bits: mesh network hash (truncated FNV-1a)]
 * Byte 3:      [8 bits: L2CAP PSM (0 = not supported, 128-255 = dynamic PSM)]
 * Bytes 4-15:  [12 bytes: truncated SHA-256 of X25519 public key]
 * ```
 *
 * **BLE size constraint:** The advertisement payload is encoded as a second
 * 128-bit service UUID alongside the 32-bit advertisement UUID (`0x4d455348`
 * = `"MESH"`). Both fit in a single 27-byte ad packet. This codec produces
 * the 16-byte payload that maps to the data UUID's 128 bits.
 *
 * The 32-bit advertisement UUID is used for scan filtering. The 128-bit
 * GATT service UUID (`4d455348-0001-...`) is used for GATT service discovery
 * after connection.
 *
 * **Key hash = wire peer ID:** The 12-byte key hash in the advertisement is
 * identical to the wire protocol's 12-byte peer ID (first 12 bytes of SHA-256).
 * No dual-ID mapping is needed.
 *
 * **Mesh network hash:** An 8-bit hash of the `appId` string for pre-connection
 * filtering. `0x00` means no filtering. 8 bits gives ~1/256 false positive rate.
 *
 * **L2CAP PSM:** The dynamically assigned L2CAP CoC PSM for this peer. When
 * non-zero, other peers can skip the GATT handshake's PSM exchange and connect
 * directly via L2CAP. BLE dynamic PSMs are in the range 128–255 (fits in 1 byte).
 */
internal object AdvertisementCodec {

    const val SIZE = 16
    const val KEY_HASH_SIZE = 12
    const val MESH_HASH_SIZE = 1

    /**
     * Encode a BLE advertisement payload.
     *
     * @param publicKeyHash SHA-256 hash of the X25519 public key (≥12 bytes).
     *   Only the first 12 bytes are used (matches wire peer ID).
     * @param meshHash 8-bit hash of the appId for pre-connection filtering.
     *   `0` means no filtering (connects to all MeshLink peers).
     * @param l2capPsm L2CAP CoC PSM (0 = not supported, 128-255 = dynamic PSM).
     */
    fun encode(
        versionMajor: Int,
        versionMinor: Int,
        powerMode: Int,
        publicKeyHash: ByteArray,
        meshHash: UByte = 0u,
        l2capPsm: Int = 0,
    ): ByteArray {
        require(publicKeyHash.size >= KEY_HASH_SIZE) {
            "publicKeyHash must be at least $KEY_HASH_SIZE bytes, got ${publicKeyHash.size}"
        }

        val major = versionMajor.coerceIn(0, 15)
        val minor = versionMinor.coerceIn(0, 255)
        val power = powerMode.coerceIn(0, 15)

        val result = ByteArray(SIZE)
        result[0] = ((major shl 4) or power).toByte()
        result[1] = minor.toByte()
        result[2] = meshHash.toByte()
        result[3] = l2capPsm.coerceIn(0, 255).toByte()

        publicKeyHash.copyInto(result, destinationOffset = 4, startIndex = 0, endIndex = KEY_HASH_SIZE)

        return result
    }

    fun decode(data: ByteArray): AdvertisementPayload {
        require(data.size >= SIZE) { "Advertisement payload must be at least $SIZE bytes, got ${data.size}" }

        val byte0 = data[0].toInt() and 0xFF
        val versionMajor = byte0 ushr 4
        val powerMode = byte0 and 0x0F
        val versionMinor = data[1].toInt() and 0xFF
        val meshHash = (data[2].toInt() and 0xFF).toUByte()
        val l2capPsm = data[3].toInt() and 0xFF
        val keyHash = data.copyOfRange(4, 4 + KEY_HASH_SIZE)

        return AdvertisementPayload(versionMajor, versionMinor, powerMode, keyHash, meshHash, l2capPsm)
    }

    /**
     * Compute an 8-bit mesh network hash from an appId string.
     * Uses FNV-1a 32-bit, folded to 8 bits via XOR.
     * Returns 0 if appId is null (no filtering).
     */
    fun meshHash(appId: String?): UByte {
        if (appId == null) return 0u
        var h = 0x811c9dc5u
        for (b in appId.encodeToByteArray()) {
            h = h xor (b.toUInt() and 0xFFu)
            h = h * 0x01000193u
        }
        return ((h xor (h shr 8) xor (h shr 16) xor (h shr 24)) and 0xFFu).toUByte()
    }
}

internal data class AdvertisementPayload(
    val versionMajor: Int,
    val versionMinor: Int,
    val powerMode: Int,
    val keyHash: ByteArray,
    val meshHash: UByte = 0u,
    val l2capPsm: Int = 0,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AdvertisementPayload) return false
        return versionMajor == other.versionMajor &&
            versionMinor == other.versionMinor &&
            powerMode == other.powerMode &&
            keyHash.contentEquals(other.keyHash) &&
            meshHash == other.meshHash &&
            l2capPsm == other.l2capPsm
    }

    override fun hashCode(): Int {
        var result = versionMajor
        result = 31 * result + versionMinor
        result = 31 * result + powerMode
        result = 31 * result + keyHash.contentHashCode()
        result = 31 * result + meshHash.hashCode()
        result = 31 * result + l2capPsm
        return result
    }
}
