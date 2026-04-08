package io.meshlink.transport

/**
 * Abstract BLE error categories mapped from platform-specific error codes.
 *
 * Platform transports map their native error codes (Android GATT status,
 * iOS CBError, Linux HCI errno) to these categories for consistent
 * diagnostic reporting.
 *
 * See design.md §3 "BLE error mapping" for the rationale.
 */
enum class BleError {
    /** BLE connection attempt failed (timeout, refused, out of range). */
    CONNECTION_FAILED,

    /** Noise XX handshake did not complete within the timeout. */
    HANDSHAKE_FAILED,

    /** GATT write or L2CAP send failed after retries. */
    WRITE_FAILED,

    /** Negotiated MTU is below the minimum effective payload threshold. */
    MTU_TOO_SMALL,

    /** GATT service discovery timed out or failed. */
    DISCOVERY_TIMEOUT,

    /** The MeshLink GATT service UUID was not found on the remote device. */
    SERVICE_NOT_FOUND,
}
