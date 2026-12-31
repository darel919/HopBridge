package com.github.darel919.hopbridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.github.darel919.hopbridge.hotspot.HotspotSnapshot
import java.util.Locale

@Composable
internal fun ApprovalPanel(approvalAgeMillis: Long?, onApprove: () -> Unit, onReject: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Guest approval", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            val ageSeconds = ((approvalAgeMillis ?: 0L) / 1_000L).coerceAtLeast(0L)
            Text(
                "Request received ${ageSeconds}s ago from a guest network address. HopBridge cannot verify a device name or MAC address. No outbound connection opens until you allow it.",
                style = MaterialTheme.typography.bodyMedium,
            )
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                if (maxWidth < 440.dp || LocalDensity.current.fontScale >= 1.3f) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Button(onClick = onApprove, modifier = Modifier.fillMaxWidth()) { Text("Allow once") }
                        TextButton(onClick = onReject, modifier = Modifier.fillMaxWidth()) { Text("Reject") }
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(onClick = onApprove, modifier = Modifier.weight(1f)) { Text("Allow once") }
                        TextButton(onClick = onReject, modifier = Modifier.weight(1f)) { Text("Reject") }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SessionMetricsPanel(snapshot: HotspotSnapshot.Active) {
    val totalBytes = safeTotal(snapshot.bytesToInternet, snapshot.bytesFromInternet)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Live traffic", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text(formatElapsed(snapshot.elapsedMillis), style = MaterialTheme.typography.labelLarge)
            }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val compact = maxWidth < 540.dp || LocalDensity.current.fontScale >= 1.3f
                val upload: @Composable () -> Unit = {
                    TrafficDirectionCard(
                        title = "↑ To internet",
                        rate = formatRate(snapshot.uploadBytesPerSecond),
                        total = formatBytes(snapshot.bytesToInternet),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                val download: @Composable () -> Unit = {
                    TrafficDirectionCard(
                        title = "↓ From internet",
                        rate = formatRate(snapshot.downloadBytesPerSecond),
                        total = formatBytes(snapshot.bytesFromInternet),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (compact) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        upload()
                        download()
                        TrafficDirectionCard("Total moved", formatBytes(totalBytes), null, Modifier.fillMaxWidth())
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TrafficDirectionCard(
                            title = "↑ To internet",
                            rate = formatRate(snapshot.uploadBytesPerSecond),
                            total = formatBytes(snapshot.bytesToInternet),
                            modifier = Modifier.weight(1f),
                        )
                        TrafficDirectionCard(
                            title = "↓ From internet",
                            rate = formatRate(snapshot.downloadBytesPerSecond),
                            total = formatBytes(snapshot.bytesFromInternet),
                            modifier = Modifier.weight(1f),
                        )
                        TrafficDirectionCard("Total moved", formatBytes(totalBytes), null, Modifier.weight(1f))
                    }
                }
            }
            TrafficFootnote("HTTPS streams", snapshot.activeStreams.toString())
            if (snapshot.byteLimit != null) {
                val fraction = (totalBytes.toDouble() / snapshot.byteLimit.toDouble()).toFloat().coerceIn(0f, 1f)
                androidx.compose.material3.LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                TrafficFootnote("Data limit", "${(fraction * 100).toInt()}% of ${formatBytes(snapshot.byteLimit)}")
            }
            Text(
                "Byte estimates exclude protocol overhead and are not carrier billing figures.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun PausedPanel(snapshot: HotspotSnapshot.Paused) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Resume checklist", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(
                if (snapshot.limitReached) {
                    "The session data limit was reached. Stop this session, then start another to reset the limit."
                } else if (snapshot.setup.requireGuestApproval) {
                    "Forwarding stays off until the upstream is validated. Resume checks it again and clears previous guest approvals. New guest requests will wait for approval."
                } else {
                    "Forwarding stays off until the upstream is validated. Resume checks it again. Any guest device on the protected network can use the proxy within session limits."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (snapshot.verificationEnabled && !snapshot.limitReached) {
                Text(
                    "Resume retries the operator source check. To remove that check, stop and start with it disabled in Settings.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
internal fun PausedTrafficPanel(snapshot: HotspotSnapshot.Paused) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Session totals", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            MetricRow("Sent to internet", formatBytes(snapshot.bytesToInternet))
            MetricRow("Received from internet", formatBytes(snapshot.bytesFromInternet))
            MetricRow("Total moved", formatBytes(safeTotal(snapshot.bytesToInternet, snapshot.bytesFromInternet)))
            MetricRow("Elapsed", formatElapsed(snapshot.elapsedMillis))
        }
    }
}

@Composable
internal fun FinishedPanel(snapshot: HotspotSnapshot.Finished) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Session totals", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            MetricRow("Sent to internet", formatBytes(snapshot.bytesToInternet))
            MetricRow("Received from internet", formatBytes(snapshot.bytesFromInternet))
            MetricRow("Total moved", formatBytes(safeTotal(snapshot.bytesToInternet, snapshot.bytesFromInternet)))
            MetricRow("Elapsed", formatElapsed(snapshot.elapsedMillis))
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
        androidx.compose.foundation.text.selection.SelectionContainer {
            Text(value, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun TrafficDirectionCard(title: String, rate: String, total: String?, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(rate, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            if (total != null) {
                Text("$total total", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun TrafficFootnote(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun MetricRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"), fontWeight = FontWeight.SemiBold)
    }
}

private fun safeTotal(first: Long, second: Long): Long =
    if (Long.MAX_VALUE - first.coerceAtLeast(0L) < second.coerceAtLeast(0L)) Long.MAX_VALUE
    else first.coerceAtLeast(0L) + second.coerceAtLeast(0L)

private fun formatElapsed(millis: Long): String {
    val seconds = millis.coerceAtLeast(0L) / 1_000L
    return String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3_600L, (seconds / 60L) % 60L, seconds % 60L)
}

private fun formatBytes(bytes: Long): String {
    val units = listOf("B", "kB", "MB", "GB", "TB")
    var value = bytes.coerceAtLeast(0L).toDouble()
    var unit = 0
    while (value >= 1_000.0 && unit < units.lastIndex) {
        value /= 1_000.0
        unit += 1
    }
    return if (unit == 0) "${bytes.coerceAtLeast(0L)} B" else String.format(Locale.getDefault(), "%.1f %s", value, units[unit])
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
