package io.meshlink.engine

/**
 * Port interface for transport I/O operations.
 *
 * MeshLink provides the production implementation backed by BLE transport;
 * tests provide a fake that captures sent frames.
 */
internal interface TransportActions {
    suspend fun sendFrame(peerId: ByteArray, frame: ByteArray)
    suspend fun requestConnectionPriority(peerId: ByteArray, highPriority: Boolean)
}
