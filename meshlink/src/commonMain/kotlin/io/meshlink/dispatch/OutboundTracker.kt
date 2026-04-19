package io.meshlink.dispatch

import io.meshlink.crypto.ReplayGuard
import io.meshlink.util.ByteArrayKey

/**
 * Tracks outbound message state: which peer each message targets,
 * which next-hop is used for routed sends, and the monotonic replay
 * counter for routed messages.
 *
 * Consolidates three correlated maps and the replay guard that were
 * previously scattered across MeshLink fields.
 */
internal class OutboundTracker(
    private val replayAdvance: (() -> ULong)? = null,
) {
    private val instanceReplayGuard = ReplayGuard()
    private val recipients = mutableMapOf<ByteArrayKey, ByteArray>()
    private val nextHops = mutableMapOf<ByteArrayKey, ByteArrayKey>()
    private val expectedAckRecipients = mutableMapOf<ByteArrayKey, ByteArray>()

    /** Register a direct send: message key → recipient peerId. */
    fun registerRecipient(key: ByteArrayKey, recipient: ByteArray) {
        recipients[key] = recipient
    }

    /** Register a routed send: message key → next-hop peer ID. */
    fun registerNextHop(key: ByteArrayKey, nextHopId: ByteArrayKey) {
        nextHops[key] = nextHopId
    }

    /** Look up the recipient for a message key. */
    fun recipient(key: ByteArrayKey): ByteArray? = recipients[key]

    /** Remove and return the recipient for a message key. */
    fun removeRecipient(key: ByteArrayKey): ByteArray? = recipients.remove(key)

    /** Remove and return the next-hop ID for a message key. */
    fun removeNextHop(key: ByteArrayKey): ByteArrayKey? = nextHops.remove(key)

    /** Advance the replay counter and return the new value. */
    fun advanceReplayCounter(): ULong = (replayAdvance ?: instanceReplayGuard::advance)()

    /** Snapshot of all tracked message keys (for iteration during shutdown). */
    fun allRecipientKeys(): Set<ByteArrayKey> = recipients.keys.toSet()

    /** Register the expected final recipient for a delivery ACK. */
    fun registerExpectedAckRecipient(key: ByteArrayKey, destination: ByteArray) {
        expectedAckRecipients[key] = destination
    }

    /** Look up the expected ACK recipient for a message. */
    fun expectedAckRecipient(key: ByteArrayKey): ByteArray? = expectedAckRecipients[key]

    /** Remove and return the expected ACK recipient. */
    fun removeExpectedAckRecipient(key: ByteArrayKey): ByteArray? = expectedAckRecipients.remove(key)

    /** Clear all tracked state. */
    fun clear() {
        recipients.clear()
        nextHops.clear()
        expectedAckRecipients.clear()
    }
}
