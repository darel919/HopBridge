package com.github.darel919.net2share.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.github.darel919.net2share.hotspot.HotspotSnapshot

@Composable
internal fun Header(onSource: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text("net2share", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        TextButton(onClick = onSource) { Text("Source") }
    }
}

@Composable
internal fun StatusPanel(snapshot: HotspotSnapshot, idleUplinkLabel: String) {
    val active = snapshot as? HotspotSnapshot.Active
    val paused = snapshot as? HotspotSnapshot.Paused
    val failed = snapshot as? HotspotSnapshot.Failed
    val headline = when {
        snapshot is HotspotSnapshot.Idle -> "Ready to share"
        snapshot is HotspotSnapshot.Finished -> "Session finished"
        snapshot == HotspotSnapshot.Starting -> "Starting sharing"
        paused != null -> "Sharing paused"
        failed != null -> "Needs attention"
        active?.approvalPending == true -> "Approve a device"
        active?.verificationEnabled == true && !active.proxyReady -> "Checking external source"
        active?.hasExchangedBytes == true -> "Sharing"
        active?.peerApproved == true && active.activeStreams > 0 -> "Proxy tunnel open"
        active?.peerApproved == true -> "Device approved"
        else -> "Waiting for device"
    }
    val summary = when {
        snapshot is HotspotSnapshot.Idle -> "$idleUplinkLabel is the selected Android upstream. Start a protected local Wi-Fi network."
        snapshot is HotspotSnapshot.Finished -> "Sharing is off. Restore the client’s previous proxy settings before leaving its network."
        snapshot == HotspotSnapshot.Starting -> "Checking the upstream, hotspot address and local listener."
        paused != null -> paused.reason
        failed != null -> failed.message
        active?.approvalPending == true -> "Review the request before any outbound connection is opened."
        active?.verificationEnabled == true && !active.proxyReady -> "The proxy is not forwarding traffic until the operator-controlled HTTPS check succeeds."
        active?.hasExchangedBytes == true -> "One approved device has exchanged data through the explicit HTTPS proxy."
        active?.peerApproved == true && active.activeStreams > 0 -> "A proxy tunnel is open. Waiting for relayed bytes."
        active?.peerApproved == true -> "One device is approved. Waiting for proxy traffic."
        else -> "Hotspot active. Waiting for the first proxy request from one device."
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            RadioMark(
                connected = active?.peerApproved == true,
                modifier = Modifier.align(Alignment.CenterHorizontally).width(132.dp).height(96.dp),
            )
            Text(headline, style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
            Text(summary, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (active != null) {
                Text(
                    "${active.uplinkLabel}${upstreamCostLabel(active.metered, active.upstreamCostUnknown)}",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
                val observation = active.externalObservation
                val observationText = when {
                    observation != null -> {
                        val age = ((android.os.SystemClock.elapsedRealtime() - observation.observedAtElapsedMillis) / 1_000).coerceAtLeast(0)
                        "Observed source family: ${observation.addressFamily} · ${age}s ago · not enforced"
                    }
                    active.verificationEnabled -> "External source check pending · traffic stays paused until success"
                    else -> "External address: not observed · no exit verified"
                }
                Text(observationText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (observation != null) {
                    Text(
                        "Checks run every 30 seconds. A changed address pauses sharing; a change between checks may go unseen.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (paused != null) {
                Text(
                    "Uplink: ${paused.uplinkLabel}${upstreamCostLabel(paused.metered, paused.upstreamCostUnknown)}",
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
}

private fun upstreamCostLabel(metered: Boolean, costUnknown: Boolean): String = when {
    metered -> " · metered"
    costUnknown -> " · cost unknown"
    else -> ""
}

@Composable
internal fun IdleGuidance(
    showAdvanced: Boolean,
    onAdvancedChange: (Boolean) -> Unit,
    limitEnabled: Boolean,
    limitGigabytes: Float,
    onLimitEnabled: (Boolean) -> Unit,
    onLimitGigabytes: (Float) -> Unit,
    verificationEnabled: Boolean,
    verificationEndpoint: String,
    endpointInvalid: Boolean,
    onEndpointInvalidChange: (Boolean) -> Unit,
    endpointFocusRequester: FocusRequester,
    onVerificationEnabled: (Boolean) -> Unit,
    onVerificationEndpoint: (String) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Before starting", style = MaterialTheme.typography.titleMedium)
            Text(
                "Android needs Location Services and precise location permission to create a local-only hotspot. net2share does not read or store location data. The CPU stays awake during an active session; the display can sleep.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = { onAdvancedChange(!showAdvanced) }) {
                Text(if (showAdvanced) "Hide advanced options" else "Advanced options")
            }
            if (showAdvanced) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    androidx.compose.material3.Switch(checked = limitEnabled, onCheckedChange = onLimitEnabled)
                    Text("Set a session data limit", style = MaterialTheme.typography.bodyMedium)
                }
                if (limitEnabled) {
                    Text("Pause at ${limitGigabytes.toInt()} GB · warn at 80%", style = MaterialTheme.typography.bodyMedium)
                    Slider(
                        value = limitGigabytes,
                        onValueChange = onLimitGigabytes,
                        valueRange = 1f..20f,
                        steps = 18,
                    )
                }
                androidx.compose.material3.HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    androidx.compose.material3.Switch(checked = verificationEnabled, onCheckedChange = onVerificationEnabled)
                    Text("Check external source", style = MaterialTheme.typography.bodyMedium)
                }
                Text(
                    "Optional. The HTTPS endpoint operator can see the request source address, a random request ID and server timestamp. Results stay in memory and do not enforce future routing.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (verificationEnabled) {
                    OutlinedTextField(
                        value = verificationEndpoint,
                        onValueChange = {
                            onVerificationEndpoint(it)
                            onEndpointInvalidChange(!isValidVerificationEndpoint(it.trim()))
                        },
                        modifier = Modifier.fillMaxWidth().focusRequester(endpointFocusRequester),
                        singleLine = true,
                        label = { Text("Operator HTTPS endpoint") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        isError = endpointInvalid,
                        supportingText = {
                            if (endpointInvalid) Text("Enter a public HTTPS URL on port 443.")
                        },
                    )
                    Text(
                        "The response must be JSON with requestId, addressFamily, sourceAddress and timestampMillis. A fresh successful check is required before proxy traffic starts.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

internal fun isValidVerificationEndpoint(value: String): Boolean {
    if (value.length > 3_072) return false
    val uri = runCatching { java.net.URI(value) }.getOrNull() ?: return false
    return uri.scheme?.equals("https", ignoreCase = true) == true && !uri.host.isNullOrBlank() &&
        uri.rawUserInfo == null && uri.rawFragment == null && (uri.rawQuery?.length ?: 0) <= 1_024 &&
        (uri.rawPath?.length ?: 0) <= 2_048 && (uri.port == -1 || uri.port == 443)
}

@Composable
internal fun FailurePanel(message: String) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("What happened", style = MaterialTheme.typography.titleMedium)
            Text(message, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
internal fun ActionBar(
    snapshot: HotspotSnapshot,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onResume: () -> Unit,
) {
    val active = snapshot is HotspotSnapshot.Active
    val idle = snapshot is HotspotSnapshot.Idle
    val finished = snapshot is HotspotSnapshot.Finished
    val failed = snapshot is HotspotSnapshot.Failed
    Surface(shadowElevation = 8.dp, color = MaterialTheme.colorScheme.surface) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when {
                idle || finished -> Button(onClick = onStart, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                    Text(if (finished) "Start another session" else "Start hotspot")
                }
                snapshot == HotspotSnapshot.Starting -> OutlinedButton(onClick = onStop, modifier = Modifier.fillMaxWidth().height(56.dp)) { Text("Cancel startup") }
                active -> OutlinedButton(onClick = onStop, modifier = Modifier.fillMaxWidth().height(56.dp)) { Text("Stop sharing") }
                snapshot is HotspotSnapshot.Paused && snapshot.limitReached -> {
                    OutlinedButton(onClick = onStop, modifier = Modifier.fillMaxWidth().height(56.dp)) { Text("Stop") }
                }
                snapshot is HotspotSnapshot.Paused -> {
                    Button(onClick = onResume, modifier = Modifier.weight(1f).height(56.dp)) { Text("Resume") }
                    OutlinedButton(onClick = onStop, modifier = Modifier.weight(1f).height(56.dp)) { Text("Stop") }
                }
                failed -> {
                    Button(onClick = onStart, modifier = Modifier.weight(1f).height(56.dp)) { Text("Try again") }
                    OutlinedButton(onClick = onStop, modifier = Modifier.weight(1f).height(56.dp)) { Text("Stop") }
                }
            }
        }
    }
}

@Composable
internal fun SetupNoticeDialog(
    notice: SetupNotice,
    onDismiss: () -> Unit,
    onAction: (SetupNoticeAction) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(notice.title) },
        text = { Text(notice.message) },
        confirmButton = {
            if (notice.action != null) TextButton(onClick = { onAction(notice.action) }) { Text(notice.action.label()) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

private fun SetupNoticeAction.label(): String = when (this) {
    SetupNoticeAction.OpenAppSettings -> "Open app settings"
    SetupNoticeAction.OpenLocationSettings -> "Open Location settings"
    SetupNoticeAction.OpenNotificationSettings -> "Open notification settings"
    SetupNoticeAction.ConfirmMeteredStart -> "Share anyway"
    SetupNoticeAction.ConfirmMeteredResume -> "Continue anyway"
    SetupNoticeAction.OpenSource -> "Open source"
}
