package io.meshlink.sample

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.meshlink.routing.PresenceState
import io.meshlink.util.monotonicMillis
import kotlinx.coroutines.delay
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MeshVisualizerScreen(viewModel: MeshLinkViewModel) {
    val peers by viewModel.discoveredPeers.collectAsStateWithLifecycle()
    val health by viewModel.health.collectAsStateWithLifecycle()
    val selectedPeerId by viewModel.selectedPeerId.collectAsStateWithLifecycle()
    val keyChanges by viewModel.keyChangeEvents.collectAsStateWithLifecycle()
    val textMeasurer = rememberTextMeasurer()

    var peerPositions by remember { mutableStateOf<List<Pair<String, Offset>>>(emptyList()) }

    // Refresh timer for relative timestamps
    var tick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) { while (true) { delay(2_000); tick++ } }
    @Suppress("UNUSED_EXPRESSION") tick

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Mesh Visualizer") },
                actions = {
                    // Compact status in app bar
                    Text(
                        "${health.connectedPeers} peers · ${health.powerMode.name}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(end = 16.dp),
                    )
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding),
        ) {
            // ── Identity bar (compact) ──
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        "Identity",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        viewModel.localPeerId.take(12) + "…",
                        style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (keyChanges.isNotEmpty()) {
                        Text(
                            "${keyChanges.size} key Δ",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    TextButton(onClick = { viewModel.rotateIdentity() }) {
                        Text("🔑 Rotate", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            // ── Graph (fills available space) ──
            val primaryColor = MaterialTheme.colorScheme.primary
            val onSurfaceColor = MaterialTheme.colorScheme.onSurfaceVariant

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(8.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (peers.isEmpty()) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            "No peers discovered yet",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            "Start the mesh to begin scanning",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        )
                    }
                } else {
                    Canvas(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(peers) {
                                detectTapGestures { tapOffset ->
                                    val hitRadius = 40f
                                    val tapped = peerPositions.firstOrNull { (_, pos) ->
                                        val dx = tapOffset.x - pos.x
                                        val dy = tapOffset.y - pos.y
                                        sqrt(dx * dx + dy * dy) <= hitRadius
                                    }
                                    viewModel.selectPeer(
                                        if (tapped?.first == selectedPeerId) null else tapped?.first,
                                    )
                                }
                            },
                    ) {
                        peerPositions = drawMeshGraph(
                            peers = peers,
                            selectedPeerId = selectedPeerId,
                            primaryColor = primaryColor,
                            labelColor = onSurfaceColor,
                            textMeasurer = textMeasurer,
                        )
                    }
                }
            }

            // ── Peer Detail Panel (slides up from bottom) ──
            AnimatedVisibility(visible = selectedPeerId != null) {
                val peer = peers.find { it.id == selectedPeerId }
                if (peer != null) {
                    PeerDetailCard(
                        peer = peer,
                        detail = viewModel.peerDetail(peer.id),
                        safetyNumber = viewModel.peerFingerprint(peer.id),
                        onDismiss = { viewModel.selectPeer(null) },
                        onRepinKey = { viewModel.repinKey(peer.id) },
                    )
                }
            }

            // ── Legend (compact footer) ──
            val meshColors = MeshColors()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                LegendDot(color = MaterialTheme.colorScheme.primary, label = "Self")
                LegendDot(color = meshColors.signalGood, label = "Good")
                LegendDot(color = meshColors.signalFair, label = "Fair")
                LegendDot(color = meshColors.signalPoor, label = "Poor")
            }
        }
    }
}

// ── Peer Detail Card ──

@Composable
private fun PeerDetailCard(
    peer: PeerInfo,
    detail: io.meshlink.model.PeerDetail?,
    safetyNumber: String?,
    onDismiss: () -> Unit,
    onRepinKey: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Peer Detail", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                TextButton(onClick = onDismiss) { Text("Close") }
            }
            HorizontalDivider()
            Spacer(modifier = Modifier.height(4.dp))

            // Identity
            DetailRow("Peer ID", peer.id.take(16).uppercase() + "…")
            DetailRow("Signal", "${peer.rssi} dBm (${rssiLabel(peer.rssi)})")
            DetailRow("First seen", formatRelativeTime(monotonicMillis() - peer.firstSeen))
            DetailRow("Last seen", formatRelativeTime(monotonicMillis() - peer.lastSeen))

            if (detail != null) {
                Spacer(modifier = Modifier.height(4.dp))
                HorizontalDivider()
                Spacer(modifier = Modifier.height(4.dp))

                DetailRow("Presence", presenceLabel(detail.presenceState))
                DetailRow("Connection", if (detail.isDirectNeighbor) "Direct (1-hop)" else "Multi-hop")

                val nextHop = detail.routeNextHop
                if (nextHop != null) {
                    DetailRow("Next hop", nextHop.take(12).uppercase() + "…")
                    DetailRow("Route cost", "%.2f".format(detail.routeCost ?: 0.0))
                } else {
                    DetailRow("Route", "No route")
                }

                DetailRow(
                    "Reliability",
                    "%.0f%% (%d failures)".format(
                        (1.0 - detail.nextHopFailureRate) * 100,
                        detail.nextHopFailureCount,
                    ),
                )

                detail.publicKeyHex?.let { DetailRow("Key", it.take(16).uppercase() + "…") }

                // Safety number
                if (safetyNumber != null) {
                    Spacer(modifier = Modifier.height(4.dp))
                    HorizontalDivider()
                    Spacer(modifier = Modifier.height(4.dp))
                    DetailRow("🔐 Safety Number", safetyNumber)
                    Text(
                        "Verify this matches the other device",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.5f),
                    )
                }

                // Re-pin
                TextButton(onClick = onRepinKey) { Text("📌 Re-pin Key") }
            }
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.7f))
        Text(value, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Canvas(modifier = Modifier.size(8.dp)) { drawCircle(color = color) }
        Spacer(modifier = Modifier.width(4.dp))
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

// ── Helpers ──

private fun rssiLabel(rssi: Int): String = when {
    rssi >= -60 -> "Good"; rssi >= -80 -> "Fair"; else -> "Poor"
}

private fun presenceLabel(state: PresenceState): String = when (state) {
    PresenceState.CONNECTED -> "🟢 Connected"
    PresenceState.DISCONNECTED -> "🟡 Disconnected"
    PresenceState.GONE -> "🔴 Gone"
}

private fun formatRelativeTime(deltaMs: Long): String {
    val s = deltaMs / 1_000
    return when { s < 5 -> "just now"; s < 60 -> "${s}s ago"; s < 3_600 -> "${s / 60}m ago"; else -> "${s / 3_600}h ago" }
}

// ── Drawing ──

private fun DrawScope.drawMeshGraph(
    peers: List<PeerInfo>,
    selectedPeerId: String?,
    primaryColor: Color,
    labelColor: Color,
    textMeasurer: TextMeasurer,
): List<Pair<String, Offset>> {
    val center = Offset(size.width / 2f, size.height / 2f)
    val radius = (minOf(size.width, size.height) / 2f) * 0.7f
    val selfR = 22f
    val peerR = 16f

    val positions = peers.mapIndexed { i, _ ->
        val angle = (2.0 * Math.PI * i / peers.size) - Math.PI / 2
        Offset(center.x + (radius * cos(angle)).toFloat(), center.y + (radius * sin(angle)).toFloat())
    }

    // Links
    peers.forEachIndexed { i, peer ->
        drawLine(rssiToColor(peer.rssi), center, positions[i], rssiToStrokeWidth(peer.rssi))
    }

    // Self node
    drawCircle(primaryColor, selfR, center)
    drawCircle(primaryColor.copy(alpha = 0.3f), selfR + 6f, center, style = Stroke(2f))
    val selfLabel = textMeasurer.measure("Self", TextStyle(fontSize = 9.sp, color = labelColor))
    drawText(selfLabel, topLeft = Offset(center.x - selfLabel.size.width / 2f, center.y + selfR + 4f))

    // Peer nodes
    peers.forEachIndexed { i, peer ->
        val pos = positions[i]
        if (peer.id == selectedPeerId) {
            drawCircle(Color.White, peerR + 6f, pos, style = Stroke(3f))
        }
        drawCircle(rssiToColor(peer.rssi), peerR, pos)
        val label = textMeasurer.measure(peer.id.take(4).uppercase(), TextStyle(fontSize = 9.sp, color = labelColor))
        drawText(label, topLeft = Offset(pos.x - label.size.width / 2f, pos.y + peerR + 4f))
    }

    return peers.mapIndexed { i, peer -> peer.id to positions[i] }
}

private fun rssiToColor(rssi: Int): Color {
    val c = MeshColors()
    return when { rssi >= -60 -> c.signalGood; rssi >= -80 -> c.signalFair; else -> c.signalPoor }
}

private fun rssiToStrokeWidth(rssi: Int): Float = when {
    rssi >= -60 -> 4f; rssi >= -80 -> 2.5f; else -> 1.5f
}
