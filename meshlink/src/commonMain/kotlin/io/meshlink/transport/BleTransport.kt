package io.meshlink.transport

import kotlinx.coroutines.flow.Flow

/**
 * System boundary abstraction for BLE hardware.
 * Production: AndroidBleTransport (androidMain) / AppleBleTransport (appleMain).
 * Tests: VirtualMeshTransport.
 */
interface BleTransport {

    /** The local peer identifier for this device. */
    val localPeerId: ByteArray

    /**
     * Service data to include in BLE advertisements (encoded via [io.meshlink.wire.AdvertisementCodec]).
     * Set this before calling [startAdvertisingAndScanning]. Transports include this payload
     * in scan response data (Android/Linux) or advertisement data (iOS/macOS).
     */
    var advertisementServiceData: ByteArray

    /** Start advertising and scanning. */
    suspend fun startAdvertisingAndScanning()

    /** Stop all BLE activity. */
    suspend fun stopAll()

    /** Flow of discovered peer advertisement payloads. */
    val advertisementEvents: Flow<AdvertisementEvent>

    /** Flow of peer loss events (peer stopped advertising / timed out). */
    val peerLostEvents: Flow<PeerLostEvent>

    /** Send raw bytes to a connected peer. */
    suspend fun sendToPeer(peerId: ByteArray, data: ByteArray)

    /**
     * Request BLE connection parameter adjustment for a peer.
     *
     * When [highPriority] is true, requests low-latency parameters suitable
     * for active data transfer (e.g., 15ms interval, 0 slave latency).
     * When false, requests power-efficient parameters for idle connections
     * (e.g., 100ms interval, 4 slave latency).
     *
     * The OS makes the final decision — the requested parameters may not
     * be honored. Default implementation is a no-op.
     */
    suspend fun requestConnectionPriority(peerId: ByteArray, highPriority: Boolean) {}

    /** Flow of raw bytes received from connected peers. */
    val incomingData: Flow<IncomingData>
}

/** A BLE advertisement received from a discovered peer. */
data class AdvertisementEvent(
    val peerId: ByteArray,
    val advertisementPayload: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AdvertisementEvent) return false
        return peerId.contentEquals(other.peerId) &&
            advertisementPayload.contentEquals(other.advertisementPayload)
    }

    override fun hashCode(): Int {
        var result = peerId.contentHashCode()
        result = 31 * result + advertisementPayload.contentHashCode()
        return result
    }
}

/** Raw data received from a connected BLE peer. */
data class IncomingData(
    val peerId: ByteArray,
    val data: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is IncomingData) return false
        return peerId.contentEquals(other.peerId) &&
            data.contentEquals(other.data)
    }

    override fun hashCode(): Int {
        var result = peerId.contentHashCode()
        result = 31 * result + data.contentHashCode()
        return result
    }
}

/** Notification that a previously discovered BLE peer is no longer advertising. */
data class PeerLostEvent(
    val peerId: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PeerLostEvent) return false
        return peerId.contentEquals(other.peerId)
    }

    override fun hashCode(): Int = peerId.contentHashCode()
}
