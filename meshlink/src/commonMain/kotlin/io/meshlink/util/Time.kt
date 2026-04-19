@file:kotlin.jvm.JvmName("MonotonicTime")

package io.meshlink.util

/** Monotonic clock in milliseconds (not affected by NTP or user clock changes). */
expect fun monotonicMillis(): Long

@Deprecated(
    "Renamed to monotonicMillis()",
    ReplaceWith("monotonicMillis()"),
    level = DeprecationLevel.ERROR,
)
fun currentTimeMillis(): Long = monotonicMillis()
