package com.github.darel919.net2share.ui

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.github.darel919.net2share.usage.TrafficHistoryAccess
import com.github.darel919.net2share.usage.UsagePeriod
import com.github.darel919.net2share.usage.UsageRow
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
internal fun TrafficHistoryPanel(sessionId: String?) {
    val context = LocalContext.current
    val history = remember(context) { TrafficHistoryAccess.get(context) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var period by rememberSaveable { mutableStateOf(UsagePeriod.Session) }
    var rows by remember(sessionId, period) { mutableStateOf(emptyList<UsageRow>()) }
    var loaded by remember(sessionId, period) { mutableStateOf(false) }
    var loadFailed by remember(sessionId, period) { mutableStateOf(false) }
    var refreshAfterLink by remember { mutableStateOf(0) }
    var expandedClientId by rememberSaveable(sessionId) { mutableStateOf<String?>(null) }
    var nicknameTarget by remember { mutableStateOf<DeviceUsage?>(null) }
    var nicknameText by remember { mutableStateOf("") }
    var nicknameError by remember { mutableStateOf<String?>(null) }
    var nicknameRequest by remember { mutableStateOf<Pair<Set<String>, String>?>(null) }
    var savingNickname by remember { mutableStateOf(false) }

    LaunchedEffect(expanded, sessionId, period, refreshAfterLink) {
        if (!expanded) return@LaunchedEffect
        do {
            try {
                rows = withContext(Dispatchers.IO) { history.rows(period, sessionId) }
                loaded = true
                loadFailed = false
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                loaded = true
                loadFailed = true
            }
            if (sessionId == null) return@LaunchedEffect
            delay(TRAFFIC_HISTORY_REFRESH_MILLIS)
        } while (true)
    }

    LaunchedEffect(nicknameRequest) {
        val request = nicknameRequest ?: return@LaunchedEffect
        savingNickname = true
        nicknameError = null
        try {
            withContext(Dispatchers.IO) { history.link(request.first, request.second) }
            nicknameTarget = null
            nicknameText = ""
            refreshAfterLink += 1
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            nicknameError = "Could not save this nickname. Try again."
        } finally {
            savingNickname = false
            nicknameRequest = null
        }
    }

    val devices = remember(rows) { buildDeviceUsage(rows) }
    TrafficHistoryCard(
        context = context,
        expanded = expanded,
        period = period,
        devices = devices,
        rowsLoaded = loaded,
        loadFailed = loadFailed,
        expandedClientId = expandedClientId,
        onExpandedChange = { expanded = it },
        onPeriodChange = { period = it },
        onExpandedClientChange = { expandedClientId = it },
        onNickname = {
            nicknameTarget = it
            nicknameText = if (it.isLinked) it.clientLabel.orEmpty() else ""
            nicknameError = null
        },
    )

    nicknameTarget?.let { target ->
        val offeredLabels = devices.filter { it.isLinked }
            .mapNotNull { it.clientLabel?.trim()?.takeIf(String::isNotEmpty) }
            .filterNot { it == target.clientLabel }
            .distinct()
            .take(MAX_OFFERED_LABELS)
        TrafficNicknameDialog(
            deviceName = target.clientLabel ?: "Device",
            nickname = nicknameText,
            offeredLabels = offeredLabels,
            error = nicknameError,
            saving = savingNickname,
            onNicknameChange = { nicknameText = it.take(MAX_NICKNAME_LENGTH) },
            onChooseLabel = { nicknameText = it },
            onDismiss = { if (!savingNickname) nicknameTarget = null },
            onSave = { nicknameRequest = target.memberClientIds to nicknameText.trim() },
        )
    }
}

@Composable
private fun TrafficHistoryCard(
    context: android.content.Context,
    expanded: Boolean,
    period: UsagePeriod,
    devices: List<DeviceUsage>,
    rowsLoaded: Boolean,
    loadFailed: Boolean,
    expandedClientId: String?,
    onExpandedChange: (Boolean) -> Unit,
    onPeriodChange: (UsagePeriod) -> Unit,
    onExpandedClientChange: (String?) -> Unit,
    onNickname: (DeviceUsage) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text("Traffic history", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text(
                        "View destinations by guest device.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = { onExpandedChange(!expanded) }) {
                    Text(if (expanded) "Collapse" else "Expand")
                }
            }
            if (expanded) {
                TrafficPeriodChoices(period, onPeriodChange)
                Text(
                    "Known Instagram domains are grouped as Instagram; other destinations keep their hostnames.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                when {
                    !rowsLoaded -> Text("Loading traffic history…", style = MaterialTheme.typography.bodyMedium)
                    loadFailed && devices.isEmpty() -> Text(
                        "Traffic history could not be loaded. It will retry automatically while sharing is active.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    devices.isEmpty() -> Text(
                        "No traffic recorded for this period.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    else -> TrafficDeviceList(
                        context = context,
                        devices = devices,
                        expandedClientId = expandedClientId,
                        onExpandedClientChange = onExpandedClientChange,
                        onNickname = onNickname,
                    )
                }
            }
        }
    }
}

@Composable
private fun TrafficPeriodChoices(period: UsagePeriod, onPeriodChange: (UsagePeriod) -> Unit) {
    val choices = listOf(
        UsagePeriod.Session to "Session",
        UsagePeriod.Week to "Week",
        UsagePeriod.Month to "Month",
        UsagePeriod.AllTime to "All time",
    )
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        choices.chunked(2).forEach { rowChoices ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                rowChoices.forEach { (choice, label) ->
                    FilterChip(
                        selected = period == choice,
                        onClick = { onPeriodChange(choice) },
                        label = { Text(label, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun TrafficDeviceList(
    context: android.content.Context,
    devices: List<DeviceUsage>,
    expandedClientId: String?,
    onExpandedClientChange: (String?) -> Unit,
    onNickname: (DeviceUsage) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        devices.forEachIndexed { index, device ->
            TrafficDeviceRow(
                context = context,
                device = device,
                fallbackName = "Device " + (index + 1),
                expanded = expandedClientId == device.clientId,
                onToggle = {
                    onExpandedClientChange(if (expandedClientId == device.clientId) null else device.clientId)
                },
                onNickname = { onNickname(device) },
            )
            if (index < devices.lastIndex) HorizontalDivider()
        }
    }
}

@Composable
private fun TrafficDeviceRow(
    context: android.content.Context,
    device: DeviceUsage,
    fallbackName: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    onNickname: () -> Unit,
) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onToggle, modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        (if (expanded) "▾ " else "▸ ") + (device.clientLabel ?: fallbackName),
                        modifier = Modifier.weight(1f),
                        textAlign = TextAlign.Start,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.padding(horizontal = 6.dp))
                    Text(
                        Formatter.formatShortFileSize(context, device.totalBytes),
                        style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            if (device.memberClientIds.isNotEmpty()) {
                TextButton(onClick = onNickname) { Text("Name") }
            }
        }
        if (expanded) {
            device.destinations.forEachIndexed { index, destination ->
                val branch = if (index == device.destinations.lastIndex) "└─ " else "├─ "
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 20.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        branch + destination.label,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.padding(horizontal = 8.dp))
                    Text(
                        Formatter.formatShortFileSize(context, destination.bytes),
                        style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
    }
}

@Composable
private fun TrafficNicknameDialog(
    deviceName: String,
    nickname: String,
    offeredLabels: List<String>,
    error: String?,
    saving: Boolean,
    onNicknameChange: (String) -> Unit,
    onChooseLabel: (String) -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Name " + deviceName) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Choose an existing label or type a nickname. It is saved only when you confirm.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                offeredLabels.forEach { label ->
                    TextButton(
                        onClick = { onChooseLabel(label) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(label, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Start)
                    }
                }
                OutlinedTextField(
                    value = nickname,
                    onValueChange = onNicknameChange,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Nickname") },
                    isError = error != null,
                )
                if (error != null) {
                    Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !saving) { Text("Cancel") }
        },
        confirmButton = {
            TextButton(onClick = onSave, enabled = nickname.isNotBlank() && !saving) {
                Text(if (saving) "Saving…" else "Save nickname")
            }
        },
    )
}

private data class DeviceUsage(
    val clientId: String,
    val clientLabel: String?,
    val isLinked: Boolean,
    val memberClientIds: Set<String>,
    val totalBytes: Long,
    val destinations: List<DestinationUsage>,
)

private data class DestinationUsage(val label: String, val bytes: Long)

private fun buildDeviceUsage(rows: List<UsageRow>): List<DeviceUsage> =
    rows.groupBy(UsageRow::clientId)
        .map { (clientId, deviceRows) ->
            val label = deviceRows.firstNotNullOfOrNull { row ->
                row.clientLabel.trim().takeIf(String::isNotEmpty)
            }
            val isLinked = deviceRows.any(UsageRow::isLinked)
            val memberClientIds = deviceRows.flatMapTo(linkedSetOf(), UsageRow::memberClientIds)
            val destinations = deviceRows.groupBy { displayDestination(it.destination) }
                .map { (destination, destinationRows) ->
                    DestinationUsage(destination, sumUsageBytes(destinationRows))
                }
                .sortedWith(compareByDescending<DestinationUsage> { it.bytes }.thenBy { it.label })
            DeviceUsage(clientId, label, isLinked, memberClientIds, sumUsageBytes(deviceRows), destinations)
        }
        .sortedWith(compareByDescending<DeviceUsage> { it.totalBytes }.thenBy { it.clientLabel.orEmpty() })

private fun displayDestination(destination: String): String {
    val value = destination.trim()
    if (value.isEmpty()) return "Unknown destination"
    val host = value.substringAfter("://", value)
        .substringBefore('/')
        .substringBefore('?')
        .substringBefore('#')
        .substringAfterLast('@')
        .substringBefore(':')
        .trimEnd('.')
        .lowercase(Locale.ROOT)
    val instagramDomains = listOf("instagram.com", "cdninstagram.com", "instagr.am")
    val isInstagram = instagramDomains.any { domain -> host == domain || host.endsWith(".".plus(domain)) }
    return if (isInstagram) "Instagram" else value
}

private fun sumUsageBytes(rows: Iterable<UsageRow>): Long =
    rows.fold(0L) { total, row ->
        val bytes = row.bytes.coerceAtLeast(0L)
        if (Long.MAX_VALUE - total < bytes) Long.MAX_VALUE else total + bytes
    }

private const val TRAFFIC_HISTORY_REFRESH_MILLIS = 5_000L
private const val MAX_NICKNAME_LENGTH = 60
private const val MAX_OFFERED_LABELS = 4
