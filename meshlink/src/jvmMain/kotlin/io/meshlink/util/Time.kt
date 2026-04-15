@file:JvmName("MeshLinkTime")

package io.meshlink.util

/**
 * Monotonic clock in milliseconds.
 *
 * Uses [System.nanoTime] which is monotonic within a JVM lifetime,
 * unaffected by NTP adjustments or user clock changes. Divided by
 * 1_000_000 to convert nanoseconds to milliseconds.
 *
 * Note: the epoch is arbitrary (JVM start time), not Unix epoch.
 * This is correct for MeshLink — all timers are relative durations.
 */
actual fun currentTimeMillis(): Long = System.nanoTime() / 1_000_000L
