package io.meshlink.config

import io.meshlink.power.PowerMode
import kotlin.test.*

/**
 * Coverage tests for MeshLinkConfig validation branches.
 * Tests all config validation edge cases and error conditions.
 */
class ConfigCoverageTest {

    @Test
    fun testConfigValidationMtuTooSmall() {
        // mtu must be > 21 (chunk header size)
        val config = meshLinkConfig { mtu = 20 }
        val violations = config.validate()
        assertTrue(violations.any { it.contains("mtu must be > 21") })
    }

    @Test
    fun testConfigValidationMaxMessageSizeExceedsBufferCapacity() {
        // maxMessageSize must not exceed bufferCapacity
        val config = meshLinkConfig { 
            maxMessageSize = 2000
            bufferCapacity = 1000
        }
        val violations = config.validate()
        assertTrue(violations.any { it.contains("maxMessageSize (2000) exceeds bufferCapacity (1000)") })
    }

    @Test
    fun testConfigValidationNegativeMaxMessageSize() {
        // maxMessageSize must be positive
        val config = meshLinkConfig { maxMessageSize = -100 }
        val violations = config.validate()
        assertTrue(violations.any { it.contains("maxMessageSize must be positive") })
    }

    @Test
    fun testConfigValidationNegativeBufferCapacity() {
        // bufferCapacity must be positive
        val config = meshLinkConfig { bufferCapacity = -100 }
        val violations = config.validate()
        assertTrue(violations.any { it.contains("bufferCapacity must be positive") })
    }

    @Test
    fun testConfigValidationMtuExceedsMaxMessageSize() {
        // mtu must not exceed maxMessageSize
        val config = meshLinkConfig { 
            mtu = 2000
            maxMessageSize = 1000
        }
        val violations = config.validate()
        assertTrue(violations.any { it.contains("mtu (2000) exceeds maxMessageSize (1000)") })
    }

    @Test
    fun testConfigValidationBroadcastTtlTooSmall() {
        // broadcastTtl must be >= 1
        val config = meshLinkConfig { broadcastTtl = 0u }
        val violations = config.validate()
        assertTrue(violations.any { it.contains("broadcastTtl (0) must be in range 1..maxHops") })
    }

    @Test
    fun testConfigValidationBroadcastTtlTooLarge() {
        // broadcastTtl must be <= maxHops
        val config = meshLinkConfig { 
            broadcastTtl = 15u
            maxHops = 10u
        }
        val violations = config.validate()
        assertTrue(violations.any { it.contains("broadcastTtl (15) must be in range 1..maxHops (10)") })
    }

    @Test
    fun testConfigValidationPowerModeThresholdsNotDescending() {
        // powerModeThresholds must be strictly descending
        val config = meshLinkConfig { powerModeThresholds = listOf(30, 80) } // Not descending
        val violations = config.validate()
        assertTrue(violations.any { it.contains("powerModeThresholds must be strictly descending") })
    }

    @Test
    fun testConfigValidationL2capRetryAttemptsNegative() {
        // l2capRetryAttempts must be >= 0 when l2capEnabled is true
        val config = meshLinkConfig { 
            l2capEnabled = true
            l2capRetryAttempts = -1
        }
        val violations = config.validate()
        assertTrue(violations.any { it.contains("l2capRetryAttempts (-1) must be >= 0 when l2capEnabled is true") })
    }

    @Test
    fun testConfigValidationDiagnosticBufferCapacityTooSmall() {
        // diagnosticBufferCapacity must be >= 1
        val config = meshLinkConfig { diagnosticBufferCapacity = 0 }
        val violations = config.validate()
        assertTrue(violations.any { it.contains("diagnosticBufferCapacity must be >= 1") })
    }

    @Test
    fun testConfigValidationDedupCapacityNonPositive() {
        // dedupCapacity must be positive
        val config = meshLinkConfig { dedupCapacity = 0 }
        val violations = config.validate()
        assertTrue(violations.any { it.contains("dedupCapacity must be positive") })
    }

    @Test
    fun testConfigValidationRateLimitWindowWithoutPositiveWindow() {
        // rateLimitWindowMillis must be positive when rate limiting is enabled
        val config = meshLinkConfig { 
            rateLimitMaxSends = 100
            rateLimitWindowMillis = 0L
        }
        val violations = config.validate()
        assertTrue(violations.any { it.contains("rateLimitWindowMillis must be positive when rate limiting is enabled") })
    }

    @Test
    fun testConfigValidationCircuitBreakerCooldownWithoutPositiveCooldown() {
        // circuitBreakerCooldownMillis must be positive when circuit breaker is enabled
        val config = meshLinkConfig { 
            circuitBreakerMaxFailures = 5
            circuitBreakerCooldownMillis = 0L
        }
        val violations = config.validate()
        assertTrue(violations.any { it.contains("circuitBreakerCooldownMillis must be positive when circuit breaker is enabled") })
    }

    @Test
    fun testConfigValidationEvictionGracePeriodTooSmall() {
        // evictionGracePeriodMillis must be >= 5000
        val config = meshLinkConfig { evictionGracePeriodMillis = 4000L }
        val violations = config.validate()
        assertTrue(violations.any { it.contains("evictionGracePeriodMillis (4000) must be in range 5000..60000") })
    }

    @Test
    fun testConfigValidationEvictionGracePeriodTooLarge() {
        // evictionGracePeriodMillis must be <= 60000
        val config = meshLinkConfig { evictionGracePeriodMillis = 70000L }
        val violations = config.validate()
        assertTrue(violations.any { it.contains("evictionGracePeriodMillis (70000) must be in range 5000..60000") })
    }

    @Test
    fun testConfigValidationL2capBackpressureWindowTooSmall() {
        // l2capBackpressureWindowMillis must be >= 3000
        val config = meshLinkConfig { l2capBackpressureWindowMillis = 2000L }
        val violations = config.validate()
        assertTrue(violations.any { it.contains("l2capBackpressureWindowMillis (2000) must be in range 3000..15000") })
    }

    @Test
    fun testConfigValidationL2capBackpressureWindowTooLarge() {
        // l2capBackpressureWindowMillis must be <= 15000
        val config = meshLinkConfig { l2capBackpressureWindowMillis = 20000L }
        val violations = config.validate()
        assertTrue(violations.any { it.contains("l2capBackpressureWindowMillis (20000) must be in range 3000..15000") })
    }

    @Test
    fun testConfigValidationAckWindowMaxLessThanMin() {
        // ackWindowMax must be >= ackWindowMin
        val config = meshLinkConfig { 
            ackWindowMin = 10
            ackWindowMax = 5
        }
        val violations = config.validate()
        assertTrue(violations.any { it.contains("ackWindowMax (5) must be >= ackWindowMin (10)") })
    }

    @Test
    fun testConfigValidationMaxConcurrentInboundSessionsNonPositive() {
        // maxConcurrentInboundSessions must be positive
        val config = meshLinkConfig { maxConcurrentInboundSessions = 0 }
        val violations = config.validate()
        assertTrue(violations.any { it.contains("maxConcurrentInboundSessions must be positive") })
    }

    @Test
    fun testConfigValidationDeliveryTimeoutNegative() {
        // deliveryTimeoutMillis must be non-negative
        val config = meshLinkConfig { deliveryTimeoutMillis = -1000L }
        val violations = config.validate()
        assertTrue(violations.any { it.contains("deliveryTimeoutMillis must be non-negative") })
    }

    @Test
    fun testConfigValidationDeliveryTimeoutExceedsBufferTtl() {
        // deliveryTimeoutMillis must be <= bufferTtlMillis when both are positive
        val config = meshLinkConfig { 
            deliveryTimeoutMillis = 60000L
            bufferTtlMillis = 30000L
        }
        val violations = config.validate()
        assertTrue(violations.any { it.contains("deliveryTimeoutMillis (60000) must be <= bufferTtlMillis (30000)") })
    }

    @Test
    fun testConfigValidationChunkInactivityTimeoutExceedsBufferTtl() {
        // chunkInactivityTimeoutMillis must be < bufferTtlMillis when bufferTtlMillis > 0
        val config = meshLinkConfig { 
            chunkInactivityTimeoutMillis = 60000L
            bufferTtlMillis = 60000L
        }
        val violations = config.validate()
        assertTrue(violations.any { it.contains("chunkInactivityTimeoutMillis (60000) must be < bufferTtlMillis (60000)") })
    }

    @Test
    fun testConfigValidationValidConfiguration() {
        // Test a valid configuration returns no violations
        val config = meshLinkConfig {
            mtu = 185
            maxMessageSize = 10000
            bufferCapacity = 1000000
            broadcastTtl = 2u
            maxHops = 10u
            powerModeThresholds = listOf(80, 30) // Properly descending
            l2capRetryAttempts = 3
            diagnosticBufferCapacity = 256
            dedupCapacity = 100000
            evictionGracePeriodMillis = 30000L
            l2capBackpressureWindowMillis = 7000L
            ackWindowMin = 2
            ackWindowMax = 16
            maxConcurrentInboundSessions = 100
            deliveryTimeoutMillis = 30000L
            bufferTtlMillis = 900000L
            chunkInactivityTimeoutMillis = 30000L
        }
        
        val violations = config.validate()
        assertTrue(violations.isEmpty(), "Valid config should have no violations: $violations")
    }

    @Test
    fun testConfigBuilderDefaultValues() {
        // Test that builder creates valid config with defaults
        val config = meshLinkConfig {}
        val violations = config.validate()
        assertTrue(violations.isEmpty(), "Default config should be valid: $violations")
    }

    @Test
    fun testConfigPresets() {
        // Test that all config presets are valid
        val presets = listOf(
            MeshLinkConfig.smallPayloadLowLatency(),
            MeshLinkConfig.largePayloadHighThroughput(),
            MeshLinkConfig.minimalResourceUsage(),
            MeshLinkConfig.minimalOverhead()
        )
        
        presets.forEach { preset ->
            val violations = preset.validate()
            assertTrue(violations.isEmpty(), "Preset config should be valid: $violations")
        }
    }
}