package io.meshlink.diagnostics

import io.meshlink.util.monotonicMillis
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName

/** Severity level for diagnostic events emitted by the mesh engine. */
@OptIn(ExperimentalObjCName::class)
@ObjCName("MeshLinkSeverity")
enum class Severity { INFO, WARN, ERROR, FATAL }

/** Categorized diagnostic event codes for monitoring and troubleshooting. */
@OptIn(ExperimentalObjCName::class)
@ObjCName("MeshLinkDiagnosticCode")
enum class DiagnosticCode {
    L2CAP_FALLBACK,
    RATE_LIMIT_HIT,
    ROUTE_CHANGED,
    PEER_PRESENCE_EVICTED,
    BUFFER_PRESSURE,
    TRANSPORT_MODE_CHANGED,
    GOSSIP_TRAFFIC_REPORT,
    BLE_STACK_UNRESPONSIVE,
    MEMORY_PRESSURE,
    LATE_DELIVERY_ACK,
    DECRYPTION_FAILED,
    HOP_LIMIT_EXCEEDED,
    LOOP_DETECTED,
    REPLAY_REJECTED,
    MALFORMED_DATA,
    SEND_FAILED,
    NEXTHOP_UNRELIABLE,
    APP_ID_REJECTED,
    UNKNOWN_MESSAGE_TYPE,
    DELIVERY_TIMEOUT,
    HANDSHAKE_EVENT,
    DUPLICATE_IDENTITY,
}

/** A diagnostic event emitted by the mesh engine, accessible via [MeshLinkApi.diagnosticEvents]. */
@OptIn(ExperimentalObjCName::class)
@ObjCName("MeshLinkDiagnosticEvent")
data class DiagnosticEvent(
    val code: DiagnosticCode,
    val severity: Severity,
    val monotonicMillis: Long,
    val wallClockMillis: Long,
    val droppedCount: Int,
    val payload: Map<String, Any>,
)

internal class DiagnosticSink(
    private val bufferCapacity: Int = 256,
    private val clock: () -> Long = { monotonicMillis() },
    private val epochClock: () -> Long = { monotonicMillis() },
    val enabled: Boolean = true,
) {
    private val _events = MutableSharedFlow<DiagnosticEvent>(
        extraBufferCapacity = bufferCapacity,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    val events: SharedFlow<DiagnosticEvent> = _events.asSharedFlow()

    // Backward-compat buffer for deprecated drainTo()
    private val _legacyBuffer = ArrayDeque<DiagnosticEvent>(bufferCapacity)

    /** Set to true when deprecated [drainTo] is called, enabling legacy buffering. */
    private var legacyBufferActive = false

    fun emit(code: DiagnosticCode, severity: Severity, payload: String? = null) {
        if (!enabled) return
        val payloadMap: Map<String, Any> = if (payload != null) mapOf("message" to payload) else emptyMap()
        emitEvent(code, severity, payloadMap)
    }

    /**
     * Lazy-payload overload: [payloadProvider] is only called when diagnostics
     * are enabled, avoiding string allocation on hot paths.
     */
    inline fun emit(code: DiagnosticCode, severity: Severity, payloadProvider: () -> String) {
        if (!enabled) return
        emitEvent(code, severity, mapOf("message" to payloadProvider()))
    }

    @PublishedApi
    internal fun emitEvent(code: DiagnosticCode, severity: Severity, payloadMap: Map<String, Any>) {
        val event = DiagnosticEvent(
            code = code,
            severity = severity,
            monotonicMillis = clock(),
            wallClockMillis = epochClock(),
            droppedCount = 0,
            payload = payloadMap,
        )
        _events.tryEmit(event)
        // Legacy buffer always maintained for backward-compat deprecated drainTo().
        // The legacyBufferActive flag tracks whether drainTo() has been called.
        if (_legacyBuffer.size >= bufferCapacity) {
            _legacyBuffer.removeFirst()
        }
        _legacyBuffer.addLast(event)
    }

    @Deprecated(
        "Use events SharedFlow instead",
        replaceWith = ReplaceWith("events"),
        level = DeprecationLevel.ERROR,
    )
    fun drainTo(out: MutableList<DiagnosticEvent>) {
        legacyBufferActive = true
        out.addAll(_legacyBuffer)
        _legacyBuffer.clear()
    }
}
