package com.github.darel919.net2share.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import com.github.darel919.net2share.hotspot.HotspotSnapshot
import java.util.Locale

@Composable
internal fun ApprovalPanel(approvalAgeMillis: Long?, onApprove: () -> Unit, onReject: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Device approval required", style = MaterialTheme.typography.titleMedium)
            Text(
                "Request seen ${((approvalAgeMillis ?: 0L) / 1_000L).coerceAtLeast(0L)}s ago. The device supplied this session’s proxy password. No outbound connection will open until you allow it.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = onApprove, modifier = Modifier.weight(1f)) { Text("Allow once") }
                OutlinedButton(onClick = onReject, modifier = Modifier.weight(1f)) { Text("Reject") }
            }
        }
    }
}

@Composable
internal fun SessionMetricsPanel(snapshot: HotspotSnapshot.Active, onShowDiagnostics: () -> Unit) {
    val totalBytes = snapshot.bytesToInternet + snapshot.bytesFromInternet
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Session", style = MaterialTheme.typography.titleLarge)
            MetricRow("Approved devices", if (snapshot.peerApproved) "1 of 1" else "0 of 1")
            MetricRow("Active HTTPS streams", snapshot.activeStreams.toString())
            MetricRow("Elapsed", formatElapsed(snapshot.elapsedMillis))
            MetricRow("Sent estimate", formatBytes(snapshot.bytesToInternet))
            MetricRow("Received estimate", formatBytes(snapshot.bytesFromInternet))
            MetricRow("Download", formatRate(snapshot.downloadBytesPerSecond))
            MetricRow("Upload", formatRate(snapshot.uploadBytesPerSecond))
            if (snapshot.byteLimit != null) {
                val fraction = (totalBytes.toDouble() / snapshot.byteLimit.toDouble()).toFloat().coerceIn(0f, 1f)
                androidx.compose.material3.LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                if (fraction >= 0.8f) {
                    Text("80% of the session data limit reached.", color = MaterialTheme.colorScheme.tertiary, fontWeight = FontWeight.SemiBold)
                }
            }
            Text(
                "Byte estimates exclude protocol overhead and are not carrier billing figures.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            DiagnosticsButton(snapshot.diagnostics.counts, onShowDiagnostics)
        }
    }
}

@Composable
internal fun PausedPanel(snapshot: HotspotSnapshot.Paused) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Traffic stopped", style = MaterialTheme.typography.titleMedium)
            Text(snapshot.reason, style = MaterialTheme.typography.bodyMedium)
            Text(
                if (snapshot.limitReached) {
                    "The session data limit was reached. Stop and start a new session to reset it."
                } else {
                    "Forwarding stays off until a validated upstream is confirmed. Resume creates a fresh device approval and proxy password."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (snapshot.verificationEnabled && !snapshot.limitReached) {
                Text(
                    "Resume retries the operator source check. To remove that check, stop and start with it disabled.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            MetricRow("Sent estimate", formatBytes(snapshot.bytesToInternet))
            MetricRow("Received estimate", formatBytes(snapshot.bytesFromInternet))
        }
    }
}

@Composable
internal fun FinishedPanel(snapshot: HotspotSnapshot.Finished, onShowDiagnostics: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Session totals", style = MaterialTheme.typography.titleLarge)
            MetricRow("Elapsed", formatElapsed(snapshot.elapsedMillis))
            MetricRow("Sent estimate", formatBytes(snapshot.bytesToInternet))
            MetricRow("Received estimate", formatBytes(snapshot.bytesFromInternet))
            Text(
                "Restore the client’s previous proxy setting before leaving this Wi-Fi network.",
                style = MaterialTheme.typography.bodyMedium,
            )
            DiagnosticsButton(snapshot.diagnostics.counts, onShowDiagnostics)
        }
    }
}

@Composable
internal fun KeepScreenOnControl(enabled: Boolean, onChange: (Boolean) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Keep screen on", style = MaterialTheme.typography.titleSmall)
                Text("Off by default. The CPU stays awake during sharing.", style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = enabled, onCheckedChange = onChange)
        }
    }
}

@Composable
internal fun DiagnosticsButton(counts: Map<String, Long>, onShow: () -> Unit) {
    TextButton(onClick = onShow) {
        val total = counts.values.sum()
        Text("Session details · $total events")
    }
}

@Composable
internal fun DiagnosticsDialog(counts: Map<String, Long>, onExport: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Privacy-safe session details") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Only aggregate event categories are shown. Request contents, hostnames, credentials and public addresses are not collected.")
                if (counts.isEmpty()) {
                    Text("No proxy events yet.")
                } else {
                    counts.toSortedMap().forEach { (category, count) -> MetricRow(category.replace('_', ' '), count.toString()) }
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        confirmButton = { TextButton(onClick = onExport) { Text("Save report") } },
    )
}

@Composable
internal fun DetailLine(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        SelectionContainer { Text(value, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium) }
    }
}

@Composable
private fun MetricRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
internal fun RadioMark(connected: Boolean, modifier: Modifier = Modifier) {
    val primary = MaterialTheme.colorScheme.primary
    val accent = MaterialTheme.colorScheme.tertiary
    val surface = MaterialTheme.colorScheme.surface
    val progress by animateFloatAsState(
        targetValue = if (connected) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessMediumLow),
        label = "radio connection",
    )
    Canvas(
        modifier = modifier.semantics {
            contentDescription = if (connected) "Connected radio waves around a device" else "Separated radio waves around a device"
        },
    ) {
        val stroke = 5.dp.toPx()
        val sweep = 130f + 50f * progress
        drawArc(primary, 205f, sweep, false, Offset(size.width * 0.08f, size.height * 0.06f), Size(size.width * 0.82f, size.height * 0.88f), style = Stroke(stroke, cap = StrokeCap.Round))
        drawArc(accent, 25f, sweep, false, Offset(size.width * 0.08f, size.height * 0.06f), Size(size.width * 0.82f, size.height * 0.88f), style = Stroke(stroke, cap = StrokeCap.Round))
        drawRoundRect(primary, Offset(size.width * 0.42f, size.height * 0.2f), Size(size.width * 0.16f, size.height * 0.58f), CornerRadius(12.dp.toPx()))
        drawRoundRect(surface, Offset(size.width * 0.45f, size.height * 0.28f), Size(size.width * 0.1f, size.height * 0.37f), CornerRadius(8.dp.toPx()))
    }
}

private fun formatElapsed(millis: Long): String {
    val seconds = millis / 1_000
    return String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3_600, (seconds / 60) % 60, seconds % 60)
}

private fun formatBytes(bytes: Long): String {
    val units = listOf("B", "kB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1_000 && unit < units.lastIndex) {
        value /= 1_000
        unit += 1
    }
    return if (unit == 0) "$bytes B" else String.format(Locale.getDefault(), "%.1f %s", value, units[unit])
}

private fun formatRate(bytesPerSecond: Double): String {
    if (bytesPerSecond <= 0.0) return "0 B/s"
    val units = listOf("B/s", "kB/s", "MB/s", "GB/s", "TB/s")
    var value = bytesPerSecond
    var unit = 0
    while (value >= 1_000.0 && unit < units.lastIndex) {
        value /= 1_000.0
        unit += 1
    }
    return String.format(Locale.getDefault(), "%.1f %s", value, units[unit])
}
