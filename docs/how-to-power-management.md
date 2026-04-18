# How to Manage Power Modes

Configure and control MeshLink's battery-aware BLE behavior — automatic power
tiers, manual overrides, and chunk size adaptation.

---

## Report Battery State

MeshLink cannot read battery level automatically on all platforms. Report
battery state on system battery-change broadcasts so MeshLink can adapt:

```kotlin
mesh.updateBattery(batteryPercent = 72, isCharging = false)
```

On **Android**, register a `BroadcastReceiver` for `ACTION_BATTERY_CHANGED`
and call `updateBattery()` on every change. On **iOS**, observe
`UIDevice.batteryLevelDidChange` and `UIDevice.batteryStateDidChange`.

---

## Three Automatic Power Tiers

MeshLink adjusts BLE advertising, scanning, and transfer concurrency based on
battery level:

| Mode          | Battery     | Adv Interval | Scan Duty | Max Concurrent Transfers |
|---------------|-------------|--------------|-----------|--------------------------|
| PERFORMANCE   | > 80%       | 250 ms       | 80%       | 8                        |
| BALANCED      | 30% – 80%   | 500 ms       | 50%       | 4                        |
| POWER_SAVER   | < 30%       | 1000 ms      | 17%       | 1                        |

Thresholds are configurable via `powerModeThresholds` (default: `[80, 30]`).
Downward transitions are delayed by 30 seconds (hysteresis) to prevent rapid
mode flapping. Upward transitions and charging are immediate.

---

## Chunk Size Adaptation

Chunk sizes automatically scale with power mode to balance throughput and
energy:

| Mode        | Max Chunk Payload |
|-------------|-------------------|
| PERFORMANCE | 8,192 bytes       |
| BALANCED    | 4,096 bytes       |
| POWER_SAVER | 1,024 bytes       |

The effective chunk size is `min(modeMax, mtu - 17)`.

---

## Override Automatic Mode

Lock to a specific power mode when automatic behavior isn't appropriate:

```kotlin
// Lock to PERFORMANCE mode (ignores battery level)
mesh.setCustomPowerMode(PowerMode.PERFORMANCE)

// Resume automatic battery-based mode
mesh.setCustomPowerMode(null)
```

---

## Check Current Power Mode

```kotlin
val health = mesh.meshHealth()
println("Power mode: ${health.powerMode}")
```

---

## Tune Power Thresholds

Adjust the battery thresholds that trigger mode transitions:

```kotlin
val config = meshLinkConfig {
    powerModeThresholds = listOf(90, 40)  // PERFORMANCE > 90%, BALANCED 40–90%, POWER_SAVER < 40%
}
```

---

## Further Reading

- [API Reference § Power Management](api-reference.md#power-management) —
  `updateBattery()`, `setCustomPowerMode()` API details
- [Design § Power Management](design.md) — rationale for the 3-tier model,
  hysteresis design, and connection eviction under power constraints
- [How to Debug § Power Mode Issues](how-to-debug.md#power-mode-issues) —
  troubleshooting power mode problems
