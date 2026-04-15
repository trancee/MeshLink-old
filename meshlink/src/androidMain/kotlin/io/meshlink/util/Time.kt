@file:JvmName("MeshLinkTime")

package io.meshlink.util

/**
 * Monotonic clock in milliseconds.
 *
 * Uses [android.os.SystemClock.elapsedRealtime] which is monotonic,
 * unaffected by NTP adjustments, user clock changes, or deep sleep.
 */
actual fun currentTimeMillis(): Long = android.os.SystemClock.elapsedRealtime()
