package io.meshlink.util

import platform.Foundation.NSProcessInfo

/**
 * Monotonic clock in milliseconds.
 *
 * Uses [NSProcessInfo.processInfo.systemUptime] which returns seconds
 * since boot (monotonic, unaffected by clock adjustments). Multiplied
 * by 1000 to convert to milliseconds.
 */
actual fun currentTimeMillis(): Long =
    (NSProcessInfo.processInfo.systemUptime * 1000).toLong()
