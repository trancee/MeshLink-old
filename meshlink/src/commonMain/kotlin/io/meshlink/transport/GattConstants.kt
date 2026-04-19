package io.meshlink.transport

/**
 * BLE GATT service and characteristic UUIDs for MeshLink.
 *
 * All UUIDs share the base `4d455348-xxxx-xxxx-xxxx-xxxxxxxxxxxx` derived
 * from `"MESH"` in ASCII hex (`0x4d455348`). The advertisement UUID uses
 * the Bluetooth Base UUID pattern for 32-bit space efficiency; the GATT
 * service and characteristics use full 128-bit random UUIDs with the
 * `4d455348` prefix for visual alignment.
 *
 * Single service with 4 characteristics:
 * - Control Write/Notify: handshake + gossip (write-with-response)
 * - Data Write/Notify: chunked data transfer (write-with-response)
 */
internal object GattConstants {
    /** MeshLink GATT service UUID (128-bit, used for GATT service registration) */
    const val SERVICE_UUID = "4d455348-0001-1000-8000-000000000000"

    /**
     * MeshLink 32-bit advertisement UUID (`"MESH"` = `0x4d455348`).
     *
     * Used in BLE advertisements for space efficiency (6 bytes vs 18 bytes
     * for a 128-bit UUID). The 32-bit value is embedded in the Bluetooth
     * Base UUID (`xxxxxxxx-0000-1000-8000-00805f9b34fb`).
     * The GATT service itself uses the full 128-bit [SERVICE_UUID].
     *
     * Ad packet: flags (3B) + 32-bit UUID (6B) + 128-bit data UUID (18B) = 27B (fits in 31B).
     */
    const val ADVERTISEMENT_UUID = "4d455348-0000-1000-8000-00805f9b34fb"

    /** Control Write characteristic — handshake + gossip inbound (write-with-response) */
    const val CONTROL_WRITE_UUID = "4d455348-0002-1000-8000-000000000000"

    /** Control Notify characteristic — handshake + gossip outbound (notify) */
    const val CONTROL_NOTIFY_UUID = "4d455348-0003-1000-8000-000000000000"

    /** Data Write characteristic — chunk inbound (write-with-response) */
    const val DATA_WRITE_UUID = "4d455348-0004-1000-8000-000000000000"

    /** Data Notify characteristic — chunk outbound (notify) */
    const val DATA_NOTIFY_UUID = "4d455348-0005-1000-8000-000000000000"

    /**
     * Encode a 16-byte advertisement payload as a 128-bit UUID string.
     *
     * The 16 bytes map directly to the UUID’s 128 bits in standard
     * 8-4-4-4-12 hex format. This allows the advertisement payload to be
     * carried as a second service UUID in BLE advertisements, avoiding the
     * 31-byte scan response limit that prevents using Service Data with a
     * 128-bit service UUID.
     */
    fun payloadToUuid(payload: ByteArray): String {
        require(payload.size == 16) { "Payload must be exactly 16 bytes" }
        val hex = payload.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-" +
            "${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20, 32)}"
    }

    /**
     * Decode a 128-bit UUID string back to its 16-byte payload.
     */
    fun uuidToPayload(uuid: String): ByteArray {
        val hex = uuid.replace("-", "")
        require(hex.length == 32) { "UUID hex must be 32 chars" }
        return hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
}
