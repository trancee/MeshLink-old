package io.meshlink

import io.meshlink.diagnostics.DiagnosticEvent
import io.meshlink.diagnostics.MeshHealthSnapshot
import io.meshlink.model.KeyChangeEvent
import io.meshlink.model.Message
import io.meshlink.model.MessageId
import io.meshlink.model.PeerDetail
import io.meshlink.model.PeerEvent
import io.meshlink.model.SendResult
import io.meshlink.model.TransferFailure
import io.meshlink.model.TransferProgress
import io.meshlink.power.PowerMode
import kotlinx.coroutines.flow.Flow

/**
 * Public API for all mesh networking operations.
 *
 * Implemented by [MeshLink]. Collect all [Flow] properties in a coroutine
 * scope **before** calling [start].
 */
interface MeshLinkApi {

    // ── Lifecycle ───────────────────────────────────────────────

    /**
     * Start BLE advertising, scanning, and background processing.
     *
     * Valid from `UNINITIALIZED`, `STOPPED`, or `RECOVERABLE` states.
     * Returns failure on init error. Throws [IllegalStateException] from
     * `TERMINAL` state.
     */
    fun start(): Result<Unit>

    /** Stop all networking and release resources. Idempotent and always safe to call. */
    fun stop()

    /** Pause scanning and advertising while retaining connections. No-op if not `RUNNING`. */
    fun pause()

    /** Resume from paused state. No-op if not `PAUSED`. */
    fun resume()

    // ── Messaging ───────────────────────────────────────────────

    /**
     * Send an encrypted unicast message to [recipient].
     *
     * @param recipient 12-byte peer ID of the destination
     * @param payload   application data to send
     * @param priority  buffer eviction order: `-1` low, `0` normal, `1` high
     * @return [SendResult.Sent] when transmission starts, [SendResult.Queued]
     *   when deferred (paused or route pending), or failure if rate-limited,
     *   circuit breaker tripped, or buffer full
     */
    fun send(recipient: ByteArray, payload: ByteArray, priority: Byte = 0): Result<SendResult>

    /**
     * Broadcast a signed but unencrypted message to all peers within [maxHops] radius.
     *
     * @param payload  application data to broadcast
     * @param maxHops  hop limit (clamped to `config.broadcastTtl`)
     * @param priority buffer eviction order
     * @return the [MessageId] assigned to the broadcast
     */
    fun broadcast(payload: ByteArray, maxHops: UByte, priority: Byte = 0): Result<MessageId>

    // ── Event Streams ───────────────────────────────────────────

    /** Emits [PeerEvent.Found] and [PeerEvent.Lost] when BLE neighbors appear or disappear. */
    val peers: Flow<PeerEvent>

    /** Emits received unicast and broadcast messages. */
    val messages: Flow<Message>

    /** Emits the [MessageId] when the recipient acknowledges delivery. */
    val deliveryConfirmations: Flow<MessageId>

    /** Emits when a message transfer fails, with a [io.meshlink.util.DeliveryOutcome] reason. */
    val transferFailures: Flow<TransferFailure>

    /** Emits progress updates for chunked transfers. */
    val transferProgress: Flow<TransferProgress>

    /** Emits periodic mesh health snapshots. */
    val meshHealthFlow: Flow<MeshHealthSnapshot>

    /** Emits when a peer rotates their identity key. */
    val keyChanges: Flow<KeyChangeEvent>

    /** Real-time stream of diagnostic events. */
    val diagnosticEvents: Flow<DiagnosticEvent>

    // ── Health & Diagnostics ────────────────────────────────────

    /** Returns a point-in-time snapshot of mesh state. */
    fun meshHealth(): MeshHealthSnapshot

    /** Use [diagnosticEvents] flow instead. */
    @Deprecated(
        "Use diagnosticEvents flow instead",
        replaceWith = ReplaceWith("diagnosticEvents"),
        level = DeprecationLevel.ERROR,
    )
    fun drainDiagnostics(): List<DiagnosticEvent>

    // ── Memory & State Management ───────────────────────────────

    /** Remove peers not in [seenPeers]. Returns hex IDs of removed peers. */
    fun sweep(seenPeers: Set<String>): Set<String>

    /** Remove outbound transfers older than [maxAgeMillis]. Returns count removed. */
    fun sweepStaleTransfers(maxAgeMillis: Long): Int

    /** Remove incomplete reassembly buffers older than [maxAgeMillis]. Returns count removed. */
    fun sweepStaleReassemblies(maxAgeMillis: Long): Int

    /** Remove pending messages past their TTL. Returns count removed. */
    fun sweepExpiredPendingMessages(): Int

    /** Aggressively free memory under pressure. Returns descriptions of shedding actions taken. */
    fun shedMemoryPressure(): List<String>

    // ── Routing ─────────────────────────────────────────────────

    /**
     * Manually add or update a route.
     *
     * @param destination hex-encoded 12-byte peer ID of the route destination
     * @param nextHop     hex-encoded 12-byte peer ID of the next hop
     * @param cost        composite route cost (must be > 0)
     * @param sequenceNumber Babel sequence number for route freshness
     */
    fun addRoute(destination: String, nextHop: String, cost: Double, sequenceNumber: UInt)

    // ── Power Management ────────────────────────────────────────

    /** Report current battery status. MeshLink adjusts scan duty, advertising, and transfer limits. */
    fun updateBattery(batteryPercent: Int, isCharging: Boolean)

    /** Override automatic power mode, or pass `null` to resume battery-based transitions. */
    fun setCustomPowerMode(mode: PowerMode?)

    // ── Cryptography & Identity ─────────────────────────────────

    /** Local Ed25519 static public key, or `null` if crypto is disabled. */
    val localPublicKey: ByteArray?

    /** Ed25519 key used for broadcast signature verification. */
    val broadcastPublicKey: ByteArray?

    /** Returns a peer's Ed25519 public key from the handshake, or `null` if unknown. */
    fun peerPublicKey(peerIdHex: String): ByteArray?

    /** Returns a snapshot of a single peer's connection, routing, and identity state. */
    fun peerDetail(peerIdHex: String): PeerDetail?

    /** Returns detail snapshots for all known peers. */
    fun allPeerDetails(): List<PeerDetail>

    /**
     * Compute a 12-digit symmetric safety number for out-of-band peer verification.
     *
     * Both sides compute the same number derived from SHA-256 of both peers'
     * public keys. Returns `null` if either key is unavailable.
     */
    fun peerFingerprint(peerIdHex: String): String?

    /**
     * Generate a new Ed25519 identity key pair and broadcast a signed rotation
     * announcement to all connected peers.
     */
    fun rotateIdentity(): Result<Unit>

    /**
     * Re-pin a peer's public key in strict trust mode.
     *
     * Required in `STRICT` trust mode after a peer's key changes — without
     * this, the peer's messages are rejected.
     *
     * @param peerIdHex hex-encoded 12-byte peer ID
     * @return success, or failure if crypto is disabled or the peer is unknown
     */
    fun repinKey(peerIdHex: String): Result<Unit>
}
