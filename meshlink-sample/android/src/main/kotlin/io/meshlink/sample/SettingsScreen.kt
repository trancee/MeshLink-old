package io.meshlink.sample

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.meshlink.config.MeshLinkConfig
import io.meshlink.diagnostics.MeshHealthSnapshot
import io.meshlink.power.PowerMode
import io.meshlink.util.monotonicMillis
import kotlin.math.roundToInt

// ── Route (ViewModel boundary) ──────────────────────────────────

@Composable
fun SettingsScreen(viewModel: MeshLinkViewModel) {
    val config by viewModel.currentConfig.collectAsStateWithLifecycle()
    val currentPreset by viewModel.currentPreset.collectAsStateWithLifecycle()
    val health by viewModel.health.collectAsStateWithLifecycle()
    val isRunning by viewModel.isRunning.collectAsStateWithLifecycle()
    val startTime by viewModel.startTime.collectAsStateWithLifecycle()

    SettingsScreenContent(
        config = config,
        currentPreset = currentPreset,
        health = health,
        isRunning = isRunning,
        startTime = startTime,
        localPeerId = viewModel.localPeerId,
        localPublicKey = viewModel.localPublicKey,
        onPresetSelected = viewModel::applyPreset,
        onMtuChanged = viewModel::updateMtu,
        onBatteryChanged = viewModel::updateBattery,
        onPowerModeOverride = viewModel::setCustomPowerMode,
        onSweepStale = viewModel::sweepStale,
        onShedMemory = viewModel::shedMemoryPressure,
    )
}

// ── Screen (stateless, previewable) ─────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreenContent(
    config: MeshLinkConfig,
    currentPreset: ConfigPreset,
    health: MeshHealthSnapshot,
    isRunning: Boolean,
    startTime: Long,
    localPeerId: String,
    localPublicKey: String?,
    onPresetSelected: (String) -> Unit,
    onMtuChanged: (Int) -> Unit,
    onBatteryChanged: (Int, Boolean) -> Unit,
    onPowerModeOverride: (PowerMode?) -> Unit,
    onSweepStale: () -> Unit,
    onShedMemory: () -> Unit,
) {
    Scaffold(
        topBar = { TopAppBar(title = { Text("Settings") }) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ── Mesh Status ──
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Mesh Status", style = MaterialTheme.typography.titleMedium)
                    Spacer(modifier = Modifier.height(8.dp))
                    StatusRow("Status", if (isRunning) "Running" else "Stopped")
                    StatusRow("Connected Peers", "${health.connectedPeers}")
                    StatusRow("Uptime", formatUptime(startTime))
                    StatusRow("Local Peer ID", localPeerId.take(16) + "…")
                    localPublicKey?.let { StatusRow("Public Key", it.take(16) + "…") }
                }
            }

            // ── Config Preset ──
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp).selectableGroup()) {
                    Text("Config Preset", style = MaterialTheme.typography.titleMedium)
                    Spacer(modifier = Modifier.height(8.dp))
                    ConfigPreset.entries.forEach { preset ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectable(
                                    selected = currentPreset == preset,
                                    onClick = { onPresetSelected(preset.key) },
                                    role = Role.RadioButton,
                                )
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = currentPreset == preset, onClick = null)
                            Column(modifier = Modifier.padding(start = 12.dp)) {
                                Text(preset.label, style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    preset.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            // ── MTU Slider ──
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("MTU: ${config.mtu} bytes", style = MaterialTheme.typography.titleMedium)
                    Slider(
                        value = config.mtu.toFloat(),
                        onValueChange = { onMtuChanged(it.roundToInt()) },
                        valueRange = 23f..512f,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("23", style = MaterialTheme.typography.labelSmall)
                        Text("512", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            // ── Power Management ──
            PowerManagementCard(
                currentMode = health.powerMode,
                onPowerModeOverride = onPowerModeOverride,
                onBatteryChanged = onBatteryChanged,
            )

            // ── Memory Management ──
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Memory Management", style = MaterialTheme.typography.titleMedium)
                    Spacer(modifier = Modifier.height(8.dp))
                    StatusRow("Buffer Usage", "${health.bufferUtilizationPercent}%")
                    StatusRow("Active Transfers", "${health.activeTransfers}")
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(onClick = onSweepStale, modifier = Modifier.weight(1f)) {
                            Text("Sweep Stale")
                        }
                        OutlinedButton(onClick = onShedMemory, modifier = Modifier.weight(1f)) {
                            Text("Shed Memory")
                        }
                    }
                }
            }

            // ── Configuration Details ──
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Configuration", style = MaterialTheme.typography.titleMedium)
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    ListItem(
                        headlineContent = { Text("Max Message Size") },
                        trailingContent = { Text(formatBytes(config.maxMessageSize)) },
                    )
                    HorizontalDivider()
                    ListItem(
                        headlineContent = { Text("Buffer Capacity") },
                        trailingContent = { Text(formatBytes(config.bufferCapacity)) },
                    )
                    HorizontalDivider()
                    ListItem(
                        headlineContent = { Text("Max Hops") },
                        trailingContent = { Text("${config.maxHops}") },
                    )
                    HorizontalDivider()
                    ListItem(
                        headlineContent = { Text("Broadcast TTL") },
                        trailingContent = { Text("${config.broadcastTtl}") },
                    )
                    HorizontalDivider()
                    ListItem(
                        headlineContent = { Text("Encryption Required") },
                        trailingContent = { Text(if (config.requireEncryption) "Yes" else "No") },
                    )
                }
            }

            // ── Reset ──
            Button(
                onClick = { onPresetSelected(ConfigPreset.CHAT.key) },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                ),
            ) {
                Text("Reset to Defaults")
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

// ── Extracted composables ───────────────────────────────────────

@Composable
private fun PowerManagementCard(
    currentMode: PowerMode,
    onPowerModeOverride: (PowerMode?) -> Unit,
    onBatteryChanged: (Int, Boolean) -> Unit,
) {
    var overrideIndex by rememberSaveable { mutableIntStateOf(0) }
    var batteryPercent by rememberSaveable { mutableFloatStateOf(85f) }
    var isCharging by rememberSaveable { mutableStateOf(false) }
    val modeOptions = listOf("Auto") + PowerMode.entries.map { it.name }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text("Power Management", style = MaterialTheme.typography.titleMedium)
            Spacer(modifier = Modifier.height(8.dp))
            StatusRow("Current Mode", currentMode.name)

            Spacer(modifier = Modifier.height(8.dp))
            Text("Override Mode", style = MaterialTheme.typography.labelMedium)
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                modeOptions.forEachIndexed { index, label ->
                    SegmentedButton(
                        selected = overrideIndex == index,
                        onClick = {
                            overrideIndex = index
                            onPowerModeOverride(if (index == 0) null else PowerMode.entries[index - 1])
                        },
                        shape = SegmentedButtonDefaults.itemShape(index, modeOptions.size),
                    ) {
                        Text(label, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            Text("Simulate Battery", style = MaterialTheme.typography.labelMedium)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Slider(
                    value = batteryPercent,
                    onValueChange = {
                        batteryPercent = it
                        onBatteryChanged(it.roundToInt(), isCharging)
                    },
                    valueRange = 0f..100f,
                    modifier = Modifier.weight(1f),
                )
                Text("${batteryPercent.roundToInt()}%", modifier = Modifier.padding(start = 8.dp))
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Charging")
                Switch(
                    checked = isCharging,
                    onCheckedChange = {
                        isCharging = it
                        onBatteryChanged(batteryPercent.roundToInt(), it)
                    },
                )
            }
        }
    }
}

@Composable
private fun StatusRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
    }
}

private fun formatUptime(startTimeMillis: Long): String {
    if (startTimeMillis == 0L) return "—"
    val elapsed = monotonicMillis() - startTimeMillis
    val s = (elapsed / 1_000) % 60
    val m = (elapsed / 60_000) % 60
    val h = elapsed / 3_600_000
    return buildString {
        if (h > 0) append("${h}h ")
        if (m > 0 || h > 0) append("${m}m ")
        append("${s}s")
    }
}

enum class ConfigPreset(val key: String, val label: String, val description: String) {
    CHAT("smallPayloadLowLatency", "Chat", "Text messages, low latency"),
    FILE_TRANSFER("largePayloadHighThroughput", "File Transfer", "Files up to 100 KB"),
    POWER("minimalResourceUsage", "Low Power", "IoT, wearables"),
    SENSOR("minimalOverhead", "Sensor", "Tiny readings, long intervals"),
}
