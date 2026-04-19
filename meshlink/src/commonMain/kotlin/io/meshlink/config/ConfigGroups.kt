package io.meshlink.config

import io.meshlink.crypto.TrustMode
import io.meshlink.power.PowerMode
import io.meshlink.protocol.ProtocolVersion
import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName

/**
 * Messaging behavior: payload limits, compression, and delivery settings.
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName("MeshLinkMessagingConfig")
data class MessagingConfig(
    val maxMessageSize: Int = 10_000,
    val bufferCapacity: Int = 1_048_576,
    val mtu: Int = 185,
    val maxHops: UByte = 10u,
    val broadcastTtl: UByte = 2u,
    val deliveryAckEnabled: Boolean = true,
    val compressionEnabled: Boolean = true,
    val compressionMinBytes: Int = 128,
    val paddingBlockSize: Int = 0,
    val deliveryTimeoutMillis: Long = 30_000L,
    val bufferTtlMillis: Long = 900_000L,
    val chunkInactivityTimeoutMillis: Long = 30_000L,
    val pendingMessageTtlMillis: Long = 0L,
    val pendingMessageCapacity: Int = 100,
    val relayQueueCapacity: Int = 100,
    val evictionGracePeriodMillis: Long = 30_000L,
    val maxConcurrentInboundSessions: Int = 100,
)

/**
 * Encryption, trust, and handshake settings.
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName("MeshLinkSecurityConfig")
data class SecurityConfig(
    val trustMode: TrustMode = TrustMode.STRICT,
    val requireEncryption: Boolean = true,
    val handshakeRateLimitPerSec: Int = 1,
    val nackRateLimitPerSec: Int = 10,
)

/**
 * Power management thresholds and mode overrides.
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName("MeshLinkPowerConfig")
data class PowerConfig(
    val customPowerMode: PowerMode? = null,
    val powerModeThresholds: List<Int> = listOf(80, 30),
)

/**
 * BLE transport layer settings including L2CAP and acknowledgement windows.
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName("MeshLinkTransportConfig")
data class TransportConfig(
    val l2capEnabled: Boolean = true,
    val l2capRetryAttempts: Int = 3,
    val l2capBackpressureWindowMillis: Long = 7_000L,
    val ackWindowMin: Int = 2,
    val ackWindowMax: Int = 16,
)

/**
 * Routing protocol parameters (Babel-style, RFC 8966 adapted).
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName("MeshLinkRoutingConfig")
data class RoutingConfig(
    val dedupCapacity: Int = 100_000,
    val routeCacheTtlMillis: Long = 300_000L,
    val routeDiscoveryTimeoutMillis: Long = 5_000L,
    val keepaliveIntervalMillis: Long = 0L,
    val tombstoneWindowMillis: Long = 120_000L,
    val visitedListEnabled: Boolean = true,
)

/**
 * Rate limiting and circuit breaker settings for send, broadcast,
 * inbound, and neighbor traffic.
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName("MeshLinkRateLimitConfig")
data class RateLimitConfig(
    val rateLimitMaxSends: Int = 60,
    val rateLimitWindowMillis: Long = 60_000L,
    val circuitBreakerMaxFailures: Int = 0,
    val circuitBreakerWindowMillis: Long = 60_000L,
    val circuitBreakerCooldownMillis: Long = 30_000L,
    val inboundRateLimitPerSenderPerMin: Int = 30,
    val broadcastRateLimitPerMin: Int = 10,
    val neighborAggregateLimitPerMin: Int = 100,
    val senderNeighborLimitPerMin: Int = 20,
)

/**
 * Diagnostic event buffering and redaction settings.
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName("MeshLinkDiagnosticsConfig")
data class DiagnosticsConfig(
    val diagnosticsEnabled: Boolean = true,
    val diagnosticRedactPeerIds: Boolean = false,
    val diagnosticBufferCapacity: Int = 256,
)

/**
 * Protocol version and application identity.
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName("MeshLinkProtocolConfig")
data class ProtocolConfig(
    val protocolVersion: ProtocolVersion = ProtocolVersion(1, 0),
    val appId: String? = null,
)
