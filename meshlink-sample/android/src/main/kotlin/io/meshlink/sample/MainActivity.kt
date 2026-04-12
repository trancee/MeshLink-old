package io.meshlink.sample

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle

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
        if (missing.isEmpty()) checkLocationServicesAndProceed()
        else permissionLauncher.launch(missing.toTypedArray())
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
        }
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
    val keyboardController = LocalSoftwareKeyboardController.current
    val health by viewModel.health.collectAsStateWithLifecycle()
    val logs by viewModel.logs.collectAsStateWithLifecycle()
    val isRunning by viewModel.isRunning.collectAsStateWithLifecycle()
    val isPaused by viewModel.isPaused.collectAsStateWithLifecycle()
    val peers by viewModel.discoveredPeers.collectAsStateWithLifecycle()
    val transfers by viewModel.activeTransfers.collectAsStateWithLifecycle()
    val attachment by viewModel.pendingAttachment.collectAsStateWithLifecycle()
    val activity = androidx.compose.ui.platform.LocalContext.current as? MainActivity

    var selectedPeerIndex by rememberSaveable { mutableIntStateOf(0) }
    var message by rememberSaveable { mutableStateOf("") }
    var priorityIndex by rememberSaveable { mutableIntStateOf(1) } // 0=Low, 1=Normal, 2=High

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { viewModel.attachFile(it) }
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("MeshLink Sample") }) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // ── Health status ──
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text("Mesh Health", style = MaterialTheme.typography.titleMedium)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Peers: ${health.connectedPeers}/${health.reachablePeers}")
                        Text("Mode: ${health.powerMode}")
                        Text("Buffer: ${health.bufferUtilizationPercent}%")
                    }
                }
            }

            // ── Start / Stop / Pause / Resume ──
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = {
                        if (isRunning) viewModel.stopMesh()
                        else {
                            activity?.ensurePermissions { if (it) viewModel.startMesh() }
                                ?: viewModel.startMesh()
                        }
                    },
                    modifier = Modifier.weight(1f),
                    colors = if (isRunning) {
                        ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                ) {
                    Text(if (isRunning) "Stop" else "Start")
                }
                if (isRunning) {
                    Button(
                        onClick = { if (isPaused) viewModel.resumeMesh() else viewModel.pauseMesh() },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isPaused) {
                                MaterialTheme.colorScheme.tertiary
                            } else {
                                MaterialTheme.colorScheme.secondary
                            },
                        ),
                    ) {
                        Text(if (isPaused) "Resume" else "Pause")
                    }
                }
            }

            // ── Transfer progress ──
            val activeOnly = transfers.filter { !it.isComplete && !it.isFailed }
            AnimatedVisibility(visible = activeOnly.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    activeOnly.forEach { transfer ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                transfer.label,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.width(100.dp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            LinearProgressIndicator(
                                progress = { transfer.fraction },
                                modifier = Modifier.weight(1f).padding(start = 8.dp),
                            )
                            Text(
                                "${(transfer.fraction * 100).toInt()}%",
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                    }
                }
            }

            // ── Recipient selector ──
            val peerOptions = listOf("📡 Broadcast") + peers.map { it.id.take(12) + "…" }
            var dropdownExpanded by rememberSaveable { mutableStateOf(false) }
            if (selectedPeerIndex >= peerOptions.size) selectedPeerIndex = 0

            ExposedDropdownMenuBox(
                expanded = dropdownExpanded,
                onExpandedChange = { dropdownExpanded = it },
            ) {
                OutlinedTextField(
                    value = peerOptions[selectedPeerIndex],
                    onValueChange = {},
                    readOnly = true,
                    label = { Text("Recipient") },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = dropdownExpanded) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
                    singleLine = true,
                )
                ExposedDropdownMenu(
                    expanded = dropdownExpanded,
                    onDismissRequest = { dropdownExpanded = false },
                ) {
                    peerOptions.forEachIndexed { index, label ->
                        DropdownMenuItem(
                            text = { Text(label) },
                            onClick = { selectedPeerIndex = index; dropdownExpanded = false },
                        )
                    }
                }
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
                )
            }

            // ── Message input + attach + priority + send ──
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = { filePicker.launch(arrayOf("*/*")) },
                    enabled = isRunning,
                ) {
                    Icon(Icons.Default.AttachFile, contentDescription = "Attach file")
                }
                OutlinedTextField(
                    value = message,
                    onValueChange = { message = it },
                    label = { Text("Message") },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                )
                Button(
                    onClick = {
                        keyboardController?.hide()
                        val priority = (priorityIndex - 1).toByte() // -1, 0, 1
                        if (attachment != null) {
                            if (selectedPeerIndex == 0) viewModel.broadcastFile(priority)
                            else viewModel.sendFile(peers[selectedPeerIndex - 1].id, priority)
                        } else {
                            if (selectedPeerIndex == 0) viewModel.broadcastMessage(message, priority)
                            else viewModel.sendMessage(peers[selectedPeerIndex - 1].id, message, priority)
                        }
                        message = ""
                    },
                    enabled = isRunning && (message.isNotBlank() || attachment != null),
                ) {
                    Text(
                        when {
                            attachment != null && selectedPeerIndex == 0 -> "📡"
                            attachment != null -> "📎"
                            selectedPeerIndex == 0 -> "📡"
                            else -> "Send"
                        }
                    )
                }
            }

            // ── Priority selector ──
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                listOf("Low", "Normal", "High").forEachIndexed { index, label ->
                    SegmentedButton(
                        selected = priorityIndex == index,
                        onClick = { priorityIndex = index },
                        shape = SegmentedButtonDefaults.itemShape(index, 3),
                    ) {
                        Text(label, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            HorizontalDivider()

            // ── Event log ──
            Text("Event Log", style = MaterialTheme.typography.titleMedium)

            if (logs.isNotEmpty()) {
                Text(
                    text = logs.last(),
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            val listState = rememberLazyListState()
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                state = listState,
            ) {
                items(logs) { entry ->
                    Text(entry, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 1.dp))
                }
            }
            LaunchedEffect(logs.size) {
                if (logs.isNotEmpty()) listState.scrollToItem(logs.size - 1)
            }
        }
    }
}
