package io.meshlink.power

import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName

/**
 * Device power mode controlling BLE scan duty cycle, connection limits,
 * and keepalive intervals.
 *
 * Transitions are managed automatically based on battery level, or
 * overridden manually via [MeshLinkApi.setCustomPowerMode].
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName("MeshLinkPowerMode")
enum class PowerMode { PERFORMANCE, BALANCED, POWER_SAVER }
