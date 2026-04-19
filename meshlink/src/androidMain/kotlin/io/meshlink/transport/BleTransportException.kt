package io.meshlink.transport

/** Thrown when a BLE transport operation fails. */
class BleTransportException(
    message: String,
    cause: Throwable? = null,
    val errorCategory: BleError? = null,
) : Exception(message, cause)
