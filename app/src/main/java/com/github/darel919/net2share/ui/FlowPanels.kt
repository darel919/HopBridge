package com.github.darel919.net2share.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.Canvas
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import com.github.darel919.net2share.hotspot.HotspotAccessMode
import com.github.darel919.net2share.hotspot.HotspotCustomizationAvailability
import com.github.darel919.net2share.hotspot.HotspotSettings
import com.github.darel919.net2share.hotspot.HotspotSnapshot
import com.github.darel919.net2share.hotspot.SharingMode
import com.github.darel919.net2share.hotspot.UpstreamPolicy

@Composable
internal fun HomeHeader(
    detailsEnabled: Boolean,
    onSettings: () -> Unit,
    onUpdates: () -> Unit,
    onDetails: () -> Unit,
    onSource: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("net2share", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text("Protected guest Wi-Fi and controlled proxy access", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        androidx.compose.foundation.layout.Box {
            TextButton(onClick = { menuExpanded = true }) { Text("More") }
            DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                DropdownMenuItem(text = { Text("Settings") }, onClick = { menuExpanded = false; onSettings() })
                DropdownMenuItem(text = { Text("Updates") }, onClick = { menuExpanded = false; onUpdates() })
                if (detailsEnabled) {
                    DropdownMenuItem(text = { Text("Session details") }, onClick = { menuExpanded = false; onDetails() })
                }
                DropdownMenuItem(text = { Text("Source") }, onClick = { menuExpanded = false; onSource() })
            }
        }
    }
}

@Composable
internal fun SessionStatusCard(snapshot: HotspotSnapshot, idleUplinkLabel: String) {
    val active = snapshot as? HotspotSnapshot.Active
    val paused = snapshot as? HotspotSnapshot.Paused
    val (title, detail, container, accent) = when {
        snapshot is HotspotSnapshot.Idle -> StatusCopy(
            "Ready when you are",
            "Share your selected connection over a protected local Wi-Fi network.",
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.primary,
        )
        snapshot is HotspotSnapshot.Starting -> StatusCopy(
            "Preparing your network",
            "Checking the upstream, hotspot address and local setup service.",
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.secondary,
        )
        snapshot is HotspotSnapshot.Finished -> StatusCopy(
            "Session ended",
            "Restore the client’s previous proxy settings before leaving its Wi-Fi network.",
            MaterialTheme.colorScheme.surfaceContainerLow,
            MaterialTheme.colorScheme.primary,
        )
        paused != null -> StatusCopy(
            "Traffic is paused",
            paused.reason,
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.tertiary,
        )
        snapshot is HotspotSnapshot.Failed -> StatusCopy(
            "Sharing needs attention",
            snapshot.message,
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.error,
        )
        active?.approvalPending == true -> StatusCopy(
            "A guest is waiting",
            "Review the request before opening any outbound connection.",
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.tertiary,
        )
        active?.verificationEnabled == true && !active.proxyReady -> StatusCopy(
            "Checking the external source",
            "Forwarding stays off until the operator-controlled HTTPS check succeeds.",
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.secondary,
        )
        active?.hasExchangedBytes == true -> StatusCopy(
            "Sharing is live",
            if (active.setup.requireGuestApproval) {
                "An approved guest has exchanged data through the explicit HTTPS proxy."
            } else {
                "Guest devices have exchanged data through the explicit HTTPS proxy."
            },
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.primary,
        )
        active?.peerApproved == true -> StatusCopy(
            "Guest address approved",
            "The session is ready for proxy traffic from this guest address.",
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.primary,
        )
        active != null -> StatusCopy(
            if (active.setup.requireGuestApproval) "Waiting for a guest" else "Ready for guests",
            if (active.setup.requireGuestApproval) {
                "The protected Wi-Fi network is ready. Scan the guest setup code; the first proxy request will wait for your approval."
            } else {
                "The protected Wi-Fi network is ready. Guests can scan the setup code and use the proxy within session limits."
            },
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.primary,
        )
        else -> StatusCopy("Sharing needs attention", "Start a new session to try again.", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.error)
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = container),
    ) {
        Column(Modifier.padding(horizontal = 22.dp, vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Surface(color = accent, shape = CircleShape) {
                        androidx.compose.foundation.layout.Box(
                            Modifier.padding(5.dp).semantics { contentDescription = "Current session status" },
                        ) {}
                    }
                    Text("SESSION", style = MaterialTheme.typography.labelLarge, color = accent, fontWeight = FontWeight.Bold)
                }
                NetworkSignalMark(
                    connected = active?.peerApproved == true || active?.hasExchangedBytes == true,
                    tint = accent,
                    modifier = Modifier.size(width = 64.dp, height = 54.dp),
                )
            }
            Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Text(detail, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            val uplink = active?.let { "${it.uplinkLabel}${upstreamCostLabel(it.metered, it.upstreamCostUnknown)}" }
                ?: paused?.let { "${it.uplinkLabel}${upstreamCostLabel(it.metered, it.upstreamCostUnknown)}" }
                ?: idleUplinkLabel
            Text("Upstream  ·  $uplink", style = MaterialTheme.typography.labelLarge, color = accent)
            if (active?.verificationEnabled == true) {
                val observation = active.externalObservation
                val check = observation?.let {
                    val age = ((android.os.SystemClock.elapsedRealtime() - it.observedAtElapsedMillis) / 1_000L).coerceAtLeast(0L)
                    "Observed ${it.addressFamily} source · ${age}s ago · not enforced"
                } ?: "External source check pending"
                Text(check, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun NetworkSignalMark(connected: Boolean, tint: Color, modifier: Modifier = Modifier) {
    Canvas(
        modifier = modifier.semantics {
            contentDescription = if (connected) "Guest connection approved" else "Guest connection waiting"
        },
    ) {
        val stroke = 3.dp.toPx()
        val sweep = if (connected) 132f else 108f
        drawArc(
            color = tint,
            startAngle = 205f,
            sweepAngle = sweep,
            useCenter = false,
            topLeft = Offset(size.width * 0.05f, size.height * 0.06f),
            size = Size(size.width * 0.9f, size.height * 0.88f),
            style = Stroke(stroke, cap = StrokeCap.Round),
        )
        drawArc(
            color = tint,
            startAngle = 27f,
            sweepAngle = sweep,
            useCenter = false,
            topLeft = Offset(size.width * 0.05f, size.height * 0.06f),
            size = Size(size.width * 0.9f, size.height * 0.88f),
            style = Stroke(stroke, cap = StrokeCap.Round),
        )
        drawRoundRect(
            color = tint,
            topLeft = Offset(size.width * 0.43f, size.height * 0.23f),
            size = Size(size.width * 0.14f, size.height * 0.56f),
            cornerRadius = CornerRadius(6.dp.toPx()),
        )
    }
}

@Composable
internal fun HotspotSettingsSummary(
    settings: HotspotSettings,
    availability: HotspotCustomizationAvailability,
    onOpenSettings: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text("Guest Wi-Fi", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                val status = when {
                    !availability.available -> "Android will provide the protected network details."
                    settings.customCredentialsRequested -> "Custom network details are ready."
                    else -> "Android will choose a protected name and password."
                }
                Text(status, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (availability.available && settings.ssid.isNotEmpty()) {
                    Text("Network name  ·  ${settings.ssid}", style = MaterialTheme.typography.bodySmall)
                }
                Text(
                    "Sharing mode  ·  ${sharingModeSummaryLabel(settings.sharingMode)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onOpenSettings) { Text("Configure") }
        }
    }
}

@Composable
internal fun HotspotSettingsCard(
    settings: HotspotSettings,
    availability: HotspotCustomizationAvailability,
    onSettingsChange: (HotspotSettings) -> Unit,
) {
    var revealPassword by remember { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("Guest Wi-Fi", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(
                "Choose the network guests will join. Leave both fields empty to use Android’s protected credentials.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Some devices cannot host guest Wi-Fi while keeping an upstream Wi-Fi connection. If Android reports that limit, net2share can try Wi-Fi Direct when the device and its firmware support it. The session stops if that would drop the current Wi-Fi connection. Wi-Fi Direct uses a separate guest Wi-Fi name and password, so clear a custom name and password before using this fallback.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SharingModeSelector(settings, onSettingsChange)
            UpstreamPolicySelector(settings, onSettingsChange)
            if (settings.sharingMode == SharingMode.ENHANCED) {
                Text(
                    "Enhanced transparent tethering is experimental and is not qualified or enabled in this build yet. Starting in Enhanced mode will fail closed: no hotspot will be started and there is no automatic fallback to the standard proxy. Choose Automatic or Standard to share in this build.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (!availability.available) {
                Text(
                    availability.explanation,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (settings.customCredentialsRequested) {
                    Text("Saved custom details cannot be applied on this device.", color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { onSettingsChange(settings.copy(ssid = "", passphrase = "")) }) { Text("Clear custom details") }
                }
            } else {
                OutlinedTextField(
                    value = settings.ssid,
                    onValueChange = { onSettingsChange(settings.copy(ssid = it)) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Wi-Fi name") },
                    supportingText = { Text("Up to 32 UTF-8 bytes") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, autoCorrect = false),
                )
                OutlinedTextField(
                    value = settings.passphrase,
                    onValueChange = { onSettingsChange(settings.copy(passphrase = it)) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Wi-Fi password") },
                    supportingText = { Text("8 to 63 printable ASCII characters") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrect = false),
                    visualTransformation = if (revealPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(
                            onClick = { revealPassword = !revealPassword },
                            modifier = Modifier.semantics {
                                contentDescription = if (revealPassword) "Hide Wi-Fi password" else "Show Wi-Fi password"
                            },
                        ) {
                            Text(if (revealPassword) "Hide" else "Show")
                        }
                    },
                )
                if (settings.customCredentialsRequested && (settings.ssid.isEmpty() || settings.passphrase.isEmpty())) {
                    Text("Enter both values, or clear both to use Android’s credentials.", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun SharingModeSelector(
    settings: HotspotSettings,
    onSettingsChange: (HotspotSettings) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Sharing mode", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        SettingsRadioOption(
            title = "Automatic",
            description = "Uses the standard proxy in this build until enhanced tethering is qualified.",
            selected = settings.sharingMode == SharingMode.AUTOMATIC,
            onSelect = { onSettingsChange(settings.copy(sharingMode = SharingMode.AUTOMATIC)) },
        )
        SettingsRadioOption(
            title = "Enhanced (experimental — unavailable)",
            description = "Transparent tethering guests can use without configuring a proxy. Not qualified or enabled in this build yet.",
            selected = settings.sharingMode == SharingMode.ENHANCED,
            onSelect = { onSettingsChange(settings.copy(sharingMode = SharingMode.ENHANCED)) },
        )
        SettingsRadioOption(
            title = "Standard",
            description = "Protected guest Wi-Fi with the existing explicit proxy setup.",
            selected = settings.sharingMode == SharingMode.STANDARD,
            onSelect = { onSettingsChange(settings.copy(sharingMode = SharingMode.STANDARD)) },
        )
    }
}

@Composable
private fun SettingsRadioOption(
    title: String,
    description: String,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .selectable(selected = selected, onClick = onSelect, role = Role.RadioButton),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun UpstreamPolicySelector(
    settings: HotspotSettings,
    onSettingsChange: (HotspotSettings) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Upstream route", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(
            "Applies to enhanced tethering, which is unavailable in this build. The standard proxy uses Android’s validated active network and this choice does not change its behavior.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SettingsRadioOption(
            title = "Require VPN",
            description = "Enhanced mode must use the selected VPN and must never fall back to a direct connection.",
            selected = settings.upstreamPolicy == UpstreamPolicy.VPN_REQUIRED,
            onSelect = { onSettingsChange(settings.copy(upstreamPolicy = UpstreamPolicy.VPN_REQUIRED)) },
        )
        SettingsRadioOption(
            title = "Allow direct connection",
            description = "Enhanced mode may use a direct physical network only when explicitly selected here.",
            selected = settings.upstreamPolicy == UpstreamPolicy.DIRECT_ALLOWED,
            onSelect = { onSettingsChange(settings.copy(upstreamPolicy = UpstreamPolicy.DIRECT_ALLOWED)) },
        )
    }
}

private fun sharingModeSummaryLabel(mode: SharingMode): String = when (mode) {
    SharingMode.AUTOMATIC -> "Automatic (standard proxy in this build)"
    SharingMode.ENHANCED -> "Enhanced (experimental — unavailable in this build)"
    SharingMode.STANDARD -> "Standard"
}

@Composable
internal fun HotspotReservationCard(
    ssid: String,
    passphrase: String,
    accessMode: HotspotAccessMode = HotspotAccessMode.LocalHotspot,
) {
    var revealPassword by remember { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Guest Wi-Fi", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            DetailLine("Network name", ssid)
            DetailLine("Wi-Fi password", if (revealPassword) passphrase else "••••••••••••")
            TextButton(onClick = { revealPassword = !revealPassword }) {
                Text(if (revealPassword) "Hide Wi-Fi password" else "Show Wi-Fi password")
            }
            Text(
                if (accessMode == HotspotAccessMode.WifiDirectGroupOwner) {
                    "Wi-Fi Direct is carrying this protected guest network. Scan the Wi-Fi QR code to join as an ordinary Wi-Fi device; no app is required."
                } else {
                    "These are the protected Wi-Fi credentials Android reserved for this session. Proxy access follows the guest approval setting."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private data class StatusCopy(
    val title: String,
    val detail: String,
    val container: Color,
    val accent: Color,
)

private fun upstreamCostLabel(metered: Boolean, costUnknown: Boolean): String = when {
    metered -> " · metered"
    costUnknown -> " · cost unknown"
    else -> ""
}
