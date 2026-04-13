package io.meshlink.sample

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AssistChip
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

class MainActivity : ComponentActivity() {

    private val requiredPermissions: Array<String>
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.ACCESS_FINE_LOCATION,
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private var onPermissionResult: ((Boolean) -> Unit)? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val allGranted = grants.values.all { it }
        if (!allGranted) {
            Toast.makeText(this, "Bluetooth & Location permissions required", Toast.LENGTH_LONG).show()
        }
        if (allGranted) checkLocationServicesAndProceed()
        else {
            onPermissionResult?.invoke(false)
            onPermissionResult = null
        }
    }

    fun ensurePermissions(onResult: (granted: Boolean) -> Unit) {
        onPermissionResult = onResult
        val missing = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            checkLocationServicesAndProceed()
            return
        }
        // If the user previously denied with "Don't ask again", the system
        // won't show the dialog. Detect this and send to app Settings.
        val permanentlyDenied = missing.any { perm ->
            !shouldShowRequestPermissionRationale(perm) &&
                ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED &&
                getSharedPreferences("meshlink_prefs", MODE_PRIVATE)
                    .getBoolean("permission_requested_$perm", false)
        }
        if (permanentlyDenied) {
            Toast.makeText(
                this,
                "Bluetooth permissions permanently denied. Please enable in Settings.",
                Toast.LENGTH_LONG,
            ).show()
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = android.net.Uri.fromParts("package", packageName, null)
                }
            )
            onPermissionResult?.invoke(false)
            onPermissionResult = null
            return
        }
        // Record that we've requested these permissions at least once
        val prefs = getSharedPreferences("meshlink_prefs", MODE_PRIVATE).edit()
        for (perm in missing) {
            prefs.putBoolean("permission_requested_$perm", true)
        }
        prefs.apply()
        permissionLauncher.launch(missing.toTypedArray())
    }

    private fun checkLocationServicesAndProceed() {
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER) &&
            !lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        ) {
            Toast.makeText(this, "Enable Location Services for BLE scanning", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            onPermissionResult?.invoke(false)
        } else {
            onPermissionResult?.invoke(true)
        }
        onPermissionResult = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MeshLinkTheme { MeshLinkApp() } }
    }
}

// ── Navigation ──

private enum class Screen(val label: String, val icon: ImageVector) {
    Chat("Chat", Icons.Default.Email),
    Mesh("Mesh", Icons.Default.Share),
    Diagnostics("Diagnostics", Icons.Default.Info),
    Settings("Settings", Icons.Default.Settings),
}

@Composable
fun MeshLinkApp(viewModel: MeshLinkViewModel = viewModel()) {
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }

    Scaffold(
        bottomBar = {
            NavigationBar {
                Screen.entries.forEachIndexed { index, screen ->
                    NavigationBarItem(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        icon = { Icon(screen.icon, contentDescription = screen.label) },
                        label = { Text(screen.label) },
                    )
                }
            }
        },
    ) { innerPadding ->
        Box(modifier = Modifier.padding(bottom = innerPadding.calculateBottomPadding())) {
            when (Screen.entries[selectedTab]) {
                Screen.Chat -> ChatScreen(viewModel)
                Screen.Mesh -> MeshVisualizerScreen(viewModel)
                Screen.Diagnostics -> DiagnosticsScreen(viewModel)
                Screen.Settings -> SettingsScreen(viewModel)
            }
        }
    }
}

// ── Chat Screen ──

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(viewModel: MeshLinkViewModel) {
    val health by viewModel.health.collectAsStateWithLifecycle()
    val logs by viewModel.logs.collectAsStateWithLifecycle()
    val isRunning by viewModel.isRunning.collectAsStateWithLifecycle()
    val isPaused by viewModel.isPaused.collectAsStateWithLifecycle()
    val peers by viewModel.discoveredPeers.collectAsStateWithLifecycle()
    val transfers by viewModel.activeTransfers.collectAsStateWithLifecycle()
    val attachment by viewModel.pendingAttachment.collectAsStateWithLifecycle()
    val activity = androidx.compose.ui.platform.LocalContext.current as? MainActivity
    val keyboardController = LocalSoftwareKeyboardController.current

    var selectedPeerIndex by rememberSaveable { mutableIntStateOf(0) }
    var message by rememberSaveable { mutableStateOf("") }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { viewModel.attachFile(it) }
    }

    // Status bar color
    val statusColor by animateColorAsState(
        when {
            !isRunning -> MaterialTheme.colorScheme.surfaceVariant
            isPaused -> MaterialTheme.colorScheme.tertiaryContainer
            else -> MaterialTheme.colorScheme.primaryContainer
        },
        label = "statusColor",
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("MeshLink") },
                actions = {
                    // Compact status in the app bar
                    Text(
                        "${health.connectedPeers} peers · ${health.powerMode}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                    // Start/Stop toggle
                    FilledIconButton(
                        onClick = {
                            if (isRunning) viewModel.stopMesh()
                            else {
                                activity?.ensurePermissions { if (it) viewModel.startMesh() }
                                    ?: viewModel.startMesh()
                            }
                        },
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = if (isRunning) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.primary,
                        ),
                    ) {
                        Icon(
                            if (isRunning) Icons.Default.Stop else Icons.Default.PlayArrow,
                            contentDescription = if (isRunning) "Stop" else "Start",
                        )
                    }
                    // Pause/Resume (only when running)
                    if (isRunning) {
                        IconButton(
                            onClick = { if (isPaused) viewModel.resumeMesh() else viewModel.pauseMesh() },
                        ) {
                            Text(
                                if (isPaused) "▶️" else "⏸️",
                                style = MaterialTheme.typography.titleMedium,
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding),
        ) {
            // ── Status bar ──
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(statusColor)
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    when {
                        !isRunning -> "Stopped"
                        isPaused -> "Paused"
                        else -> "Running · ${health.connectedPeers}/${health.reachablePeers} peers"
                    },
                    style = MaterialTheme.typography.labelMedium,
                )
                Text(
                    "Buffer: ${health.bufferUtilizationPercent}%",
                    style = MaterialTheme.typography.labelMedium,
                )
            }

            // ── Transfer progress ──
            val activeOnly = transfers.filter { !it.isComplete && !it.isFailed }
            activeOnly.forEach { transfer ->
                LinearProgressIndicator(
                    progress = { transfer.fraction },
                    modifier = Modifier.fillMaxWidth().height(3.dp),
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }

            // ── Event log (main content) ──
            val listState = rememberLazyListState()
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                state = listState,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                itemsIndexed(logs, key = { index, _ -> index }) { _, entry ->
                    LogEntry(entry)
                }
            }
            LaunchedEffect(logs.size) {
                if (logs.isNotEmpty()) listState.animateScrollToItem(logs.size - 1)
            }

            // ── Attachment chip ──
            AnimatedVisibility(visible = attachment != null) {
                val (name, bytes) = attachment ?: Pair("", ByteArray(0))
                AssistChip(
                    onClick = { viewModel.clearAttachment() },
                    label = { Text("📎 $name (${formatBytes(bytes.size)})") },
                    trailingIcon = {
                        Icon(Icons.Default.Clear, contentDescription = "Remove", modifier = Modifier.size(16.dp))
                    },
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
            }

            HorizontalDivider()

            // ── Compose bar (WhatsApp-style) ──
            val peerOptions = listOf("📡 Broadcast") + peers.map { it.id.take(8) + "…" }
            var dropdownExpanded by rememberSaveable { mutableStateOf(false) }
            if (selectedPeerIndex >= peerOptions.size) selectedPeerIndex = 0

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                // Attach
                IconButton(
                    onClick = { filePicker.launch(arrayOf("*/*")) },
                    enabled = isRunning,
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(Icons.Default.AttachFile, contentDescription = "Attach", modifier = Modifier.size(20.dp))
                }

                // Recipient chip (compact)
                ExposedDropdownMenuBox(
                    expanded = dropdownExpanded,
                    onExpandedChange = { dropdownExpanded = it },
                    modifier = Modifier.width(100.dp),
                ) {
                    OutlinedTextField(
                        value = peerOptions[selectedPeerIndex],
                        onValueChange = {},
                        readOnly = true,
                        singleLine = true,
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = dropdownExpanded) },
                        modifier = Modifier.menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
                    )
                    ExposedDropdownMenu(
                        expanded = dropdownExpanded,
                        onDismissRequest = { dropdownExpanded = false },
                    ) {
                        peerOptions.forEachIndexed { index, label ->
                            DropdownMenuItem(
                                text = { Text(label, style = MaterialTheme.typography.bodySmall) },
                                onClick = { selectedPeerIndex = index; dropdownExpanded = false },
                            )
                        }
                    }
                }

                // Message input
                OutlinedTextField(
                    value = message,
                    onValueChange = { message = it },
                    placeholder = { Text("Message", style = MaterialTheme.typography.bodySmall) },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium,
                )

                // Send button — guard: mesh must be running + something to send
                val canSend = isRunning && (message.isNotBlank() || attachment != null)
                val sendColor = if (canSend) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
                }
                FloatingActionButton(
                    onClick = {
                        if (!canSend) return@FloatingActionButton
                        keyboardController?.hide()
                        val priority: Byte = 0
                        val targetPeerId = if (selectedPeerIndex > 0 && selectedPeerIndex - 1 < peers.size) {
                            peers[selectedPeerIndex - 1].id
                        } else {
                            null
                        }
                        if (attachment != null) {
                            if (targetPeerId != null) viewModel.sendFile(targetPeerId, priority)
                            else viewModel.broadcastFile(priority)
                        } else {
                            if (targetPeerId != null) viewModel.sendMessage(targetPeerId, message, priority)
                            else viewModel.broadcastMessage(message, priority)
                        }
                        message = ""
                    },
                    modifier = Modifier.size(48.dp),
                    containerColor = sendColor,
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.Send,
                        contentDescription = "Send",
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

// ── Log entry with visual distinction ──

@Composable
private fun LogEntry(entry: String) {
    val (color, fontWeight) = when {
        entry.startsWith("📨") || entry.startsWith("📎 File from") ->
            MaterialTheme.colorScheme.primary to androidx.compose.ui.text.font.FontWeight.Medium
        entry.startsWith("📤") || entry.startsWith("📡") ->
            MaterialTheme.colorScheme.onSurface to androidx.compose.ui.text.font.FontWeight.Normal
        entry.startsWith("✅") ->
            MaterialTheme.colorScheme.tertiary to androidx.compose.ui.text.font.FontWeight.Medium
        entry.startsWith("❌") || entry.startsWith("💥") ->
            MaterialTheme.colorScheme.error to androidx.compose.ui.text.font.FontWeight.Medium
        entry.startsWith("⚠️") ->
            MaterialTheme.colorScheme.onSurfaceVariant to androidx.compose.ui.text.font.FontWeight.Normal
        entry.startsWith("🟢") || entry.startsWith("🔴") || entry.startsWith("⏸️") || entry.startsWith("▶️") ->
            MaterialTheme.colorScheme.secondary to androidx.compose.ui.text.font.FontWeight.SemiBold
        else ->
            MaterialTheme.colorScheme.onSurfaceVariant to androidx.compose.ui.text.font.FontWeight.Normal
    }

    Text(
        text = entry,
        style = MaterialTheme.typography.bodySmall.copy(
            fontFamily = FontFamily.Default,
            fontWeight = fontWeight,
            color = color,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 1.dp),
    )
}
