package com.github.darel919.net2share.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.github.darel919.net2share.hotspot.HotspotSnapshot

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
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Before starting", style = MaterialTheme.typography.titleMedium)
            Text(
                "Android needs Location Services and precise location permission to create a local-only hotspot. net2share does not read or store location data. The CPU stays awake during a session; the display can sleep.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = { onAdvancedChange(!showAdvanced) }) {
                Text(if (showAdvanced) "Hide advanced options" else "Advanced options")
            }
            if (showAdvanced) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Switch(checked = limitEnabled, onCheckedChange = onLimitEnabled)
                    Text("Set a session data limit", style = MaterialTheme.typography.bodyMedium)
                }
                if (limitEnabled) {
                    Text("Pause at ${limitGigabytes.toInt()} GB · warn at 80%", style = MaterialTheme.typography.bodyMedium)
                    Slider(value = limitGigabytes, onValueChange = onLimitGigabytes, valueRange = 1f..20f, steps = 18)
                }
                androidx.compose.material3.HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Switch(checked = verificationEnabled, onCheckedChange = onVerificationEnabled)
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
internal fun FailurePanel() {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Try again", style = MaterialTheme.typography.titleMedium)
            Text(
                "Check Android permissions and Location Services, then retry. Your Wi-Fi connection was left unchanged.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun ActionBar(
    snapshot: HotspotSnapshot,
    pendingApproval: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onResume: () -> Unit,
) {
    Surface(shadowElevation = 8.dp, color = MaterialTheme.colorScheme.surface) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp)) {
            val stacked = maxWidth < 430.dp || LocalDensity.current.fontScale >= 1.3f
            when {
                snapshot == HotspotSnapshot.Idle -> Button(onClick = onStart, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                    Text("Start sharing")
                }
                snapshot is HotspotSnapshot.Finished -> Button(onClick = onStart, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                    Text("Start another session")
                }
                snapshot == HotspotSnapshot.Starting -> OutlinedButton(onClick = onStop, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                    Text("Cancel startup")
                }
                snapshot is HotspotSnapshot.Active && pendingApproval -> TextButton(onClick = onStop, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                    Text("Stop sharing")
                }
                snapshot is HotspotSnapshot.Active -> Button(onClick = onStop, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                    Text("Stop sharing")
                }
                snapshot is HotspotSnapshot.Paused && snapshot.limitReached -> Button(onClick = onStop, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                    Text("Stop session")
                }
                snapshot is HotspotSnapshot.Paused && stacked -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Button(onClick = onResume, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) { Text("Resume sharing") }
                    TextButton(onClick = onStop, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Stop session") }
                }
                snapshot is HotspotSnapshot.Paused -> Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(onClick = onResume, modifier = Modifier.weight(1f).heightIn(min = 56.dp)) { Text("Resume sharing") }
                    TextButton(onClick = onStop, modifier = Modifier.weight(1f).heightIn(min = 56.dp)) { Text("Stop session") }
                }
                snapshot is HotspotSnapshot.Failed -> Button(onClick = onStart, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                    Text("Try again")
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
