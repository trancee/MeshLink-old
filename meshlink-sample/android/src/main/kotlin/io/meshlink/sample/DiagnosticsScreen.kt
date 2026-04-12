package io.meshlink.sample

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.meshlink.diagnostics.DiagnosticEvent
import io.meshlink.diagnostics.Severity

// ── Route (ViewModel boundary) ──────────────────────────────────

/** Route composable: collects state from ViewModel, passes to stateless Screen. */
@Composable
fun DiagnosticsScreen(viewModel: MeshLinkViewModel) {
    val allEvents by viewModel.diagnosticEvents.collectAsStateWithLifecycle()
    val filter by viewModel.severityFilter.collectAsStateWithLifecycle()

    DiagnosticsScreenContent(
        allEvents = allEvents,
        filter = filter,
        onFilterChanged = viewModel::setSeverityFilter,
        onClear = viewModel::clearDiagnostics,
    )
}

// ── Screen (stateless, previewable) ─────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DiagnosticsScreenContent(
    allEvents: List<DiagnosticEvent>,
    filter: Severity?,
    onFilterChanged: (Severity?) -> Unit,
    onClear: () -> Unit,
) {
    val events = if (filter != null) allEvents.filter { it.severity == filter } else allEvents
    val listState = rememberLazyListState()

    LaunchedEffect(events.size) {
        if (events.isNotEmpty()) listState.animateScrollToItem(events.size - 1)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Diagnostics") },
                actions = {
                    IconButton(onClick = onClear) {
                        Icon(Icons.Default.Delete, contentDescription = "Clear")
                    }
                },
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 12.dp),
        ) {
            // Severity filter chips
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = filter == null,
                    onClick = { onFilterChanged(null) },
                    label = { Text("All (${allEvents.size})") },
                )
                Severity.entries.forEach { severity ->
                    val count = allEvents.count { it.severity == severity }
                    FilterChip(
                        selected = filter == severity,
                        onClick = { onFilterChanged(if (filter == severity) null else severity) },
                        label = { Text("${severity.name} ($count)") },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = severityColor(severity).copy(alpha = 0.2f),
                        ),
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            if (events.isEmpty()) {
                Text(
                    text = if (allEvents.isEmpty()) "No diagnostic events yet.\nStart the mesh to begin."
                    else "No events match the selected filter.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                )
            } else {
                LazyColumn(
                    state = listState,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    itemsIndexed(
                        events,
                        key = { index, it -> "${it.monotonicMillis}-${it.code}-$index" },
                    ) { _, event ->
                        DiagnosticEventCard(event)
                    }
                }
            }
        }
    }
}

// ── Leaf composables ────────────────────────────────────────────

@Composable
private fun DiagnosticEventCard(event: DiagnosticEvent) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = severityColor(event.severity).copy(alpha = 0.08f),
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SeverityDot(event.severity)
                Text(event.code.name, style = MaterialTheme.typography.labelLarge, fontFamily = FontFamily.Monospace)
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    formatTimestamp(event.monotonicMillis),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (event.payload.isNotEmpty()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    event.payload.entries.joinToString(", ") { "${it.key}=${it.value}" },
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SeverityDot(severity: Severity) {
    Canvas(modifier = Modifier.size(8.dp)) { drawCircle(color = severityColor(severity)) }
}

private fun severityColor(severity: Severity): Color {
    val meshColors = MeshColors()
    return when (severity) {
        Severity.INFO -> meshColors.severityInfo
        Severity.WARN -> meshColors.severityWarn
        Severity.ERROR -> meshColors.severityError
        Severity.FATAL -> meshColors.severityFatal
    }
}

private fun formatTimestamp(monotonicMillis: Long): String {
    val s = monotonicMillis / 1000
    return "%02d:%02d.%03d".format((s / 60) % 60, s % 60, monotonicMillis % 1000)
}
