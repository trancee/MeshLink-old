package io.meshlink.transport

/**
 * GATT transport-level framing: prepend/strip the sender's 12-byte peer ID
 * on every GATT characteristic write.
 *
 * Android and iOS use different Resolvable Private Addresses (RPAs) for
 * advertising vs. GATT connections, so the BLE address seen by the scanner
 * differs from the address in the GATT server write callback. This framing
 * provides a stable, cryptographically-derived sender identifier that the
 * receiver matches against `knownPeers` from the scan phase.
 *
 * L2CAP channels do NOT use this framing — the peer identity is established
 * during the Noise XX handshake before the L2CAP channel opens.
 *
 * Wire layout per GATT write:
 * ```
 * [12-byte sender peer ID][message payload...]
 * ```
 */
internal object GattPeerIdFraming {

    /** Size of the peer ID prefix in bytes. */
    const val PREFIX_SIZE = 12

    /** Offset of the key hash within the 16-byte advertisement payload. */
    private const val ADV_KEY_HASH_OFFSET = 4

    /**
     * Extract the mesh-visible peer ID (key hash) from the transport's
     * [BleTransport.advertisementServiceData].
     *
     * The 16-byte advertisement payload has the 12-byte key hash at bytes 4–15.
     * This is the peer ID that other devices know us by after decoding our
     * advertisement. **Must** be used for framing instead of
     * [BleTransport.localPeerId] (which is a random transport-level ID).
     *
     * Falls back to [BleTransport.localPeerId] if advertisement data is not
     * yet set (pre-start).
     */
    fun meshPeerId(transport: BleTransport): ByteArray {
        val adv = transport.advertisementServiceData
        return if (adv.size >= ADV_KEY_HASH_OFFSET + PREFIX_SIZE) {
            adv.copyOfRange(ADV_KEY_HASH_OFFSET, ADV_KEY_HASH_OFFSET + PREFIX_SIZE)
        } else {
            transport.localPeerId
        }
    }

    /**
     * Wrap [payload] with the sender's [localPeerId] prefix.
     *
     * @param localPeerId The sender's 12-byte peer ID.
     * @param payload The message data to send.
     * @return A new byte array with the peer ID prepended.
     */
    fun frame(localPeerId: ByteArray, payload: ByteArray): ByteArray {
        require(localPeerId.size == PREFIX_SIZE) {
            "localPeerId must be $PREFIX_SIZE bytes, got ${localPeerId.size}"
        }
        val framed = ByteArray(PREFIX_SIZE + payload.size)
        localPeerId.copyInto(framed, 0)
        payload.copyInto(framed, PREFIX_SIZE)
        return framed
    }

    /**
     * Extract the sender peer ID and payload from a framed GATT write.
     *
     * @param framedData The raw bytes received from a GATT write.
     * @return A [FramedMessage] with the sender's peer ID and the payload,
     *   or `null` if the data is too short to contain a valid frame.
     */
    fun unframe(framedData: ByteArray): FramedMessage? {
        if (framedData.size <= PREFIX_SIZE) return null
        val senderPeerId = framedData.copyOfRange(0, PREFIX_SIZE)
        val payload = framedData.copyOfRange(PREFIX_SIZE, framedData.size)
        return FramedMessage(senderPeerId, payload)
    }

    /** A GATT write with the sender peer ID extracted from the transport prefix. */
    data class FramedMessage(
        val senderPeerId: ByteArray,
        val payload: ByteArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is FramedMessage) return false
            return senderPeerId.contentEquals(other.senderPeerId) &&
                payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int =
            31 * senderPeerId.contentHashCode() + payload.contentHashCode()
    }
}
