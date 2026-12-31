package com.github.darel919.hopbridge.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.github.darel919.hopbridge.hotspot.HotspotSnapshot
import com.github.darel919.hopbridge.setup.SetupObservationSnapshot
import kotlinx.coroutines.delay

@Composable
internal fun SetupAndQrPanel(
    snapshot: HotspotSnapshot.Active,
    setupAddressChanged: Boolean,
    onPacEnabledChange: (Boolean) -> Unit,
    onPlainHttpForwardingEnabledChange: (Boolean) -> Unit,
    onSocks5ForwardingEnabledChange: (Boolean) -> Unit,
) {
    val setupUrl = snapshot.setup.setupUrl ?: snapshot.helpUrl.takeIf(String::isNotBlank)
    val observations = snapshot.setup.observations.takeIf { it.generation == snapshot.setup.generation }
    val copyText = rememberCopyAction()
    var showObservations by remember(snapshot.sessionId) { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Connect a guest", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(
                "Join this Wi-Fi network, then use the PAC code for automatic proxy setup. Manual settings are below.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SetupAvailability(snapshot, setupAddressChanged)
            SessionQrSection(snapshot, setupUrl)
            GuestWifiDetails(snapshot)
            snapshot.setup.pacUrl?.let { pacUrl ->
                Text("Automatic proxy URL", style = MaterialTheme.typography.titleSmall)
                SelectionContainer { Text(pacUrl, style = MaterialTheme.typography.bodyMedium) }
                CopyButton("Copy PAC URL", "PAC URL", pacUrl, copyText)
            }
            PacToggle(snapshot.setup.pacEnabled, onPacEnabledChange)
            PlainHttpForwardingToggle(
                snapshot.setup.plainHttpForwardingEnabled,
                onPlainHttpForwardingEnabledChange,
            )
            Socks5ForwardingToggle(
                enabled = snapshot.setup.socks5ForwardingEnabled,
                endpoint = snapshot.socksPort?.let { port -> "${snapshot.proxyHost}:$port" },
                onChange = onSocks5ForwardingEnabledChange,
            )
            ManualProxySettings(snapshot, setupUrl, copyText)
            TextButton(onClick = { showObservations = !showObservations }) {
                Text(if (showObservations) "Hide setup activity" else "Show setup activity")
            }
            if (showObservations) SetupObservations(snapshot, observations)
        }
    }
}

@Composable
private fun GuestWifiDetails(snapshot: HotspotSnapshot.Active) {
    var expanded by remember(snapshot.sessionId) { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) {
        Text(if (expanded) "Hide Wi-Fi name and password" else "Show Wi-Fi name and password")
    }
    if (expanded) {
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                DetailLine("Network name", snapshot.ssid)
                DetailLine("Wi-Fi password", snapshot.passphrase)
            }
        }
    }
}

@Composable
private fun PlainHttpForwardingToggle(enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Switch(
            checked = enabled,
            onCheckedChange = onChange,
            modifier = Modifier.semantics { contentDescription = "Enable public HTTP forwarding" },
        )
        Column(Modifier.weight(1f)) {
            Text("Public HTTP (unencrypted)", style = MaterialTheme.typography.titleSmall)
            Text(
                if (enabled) {
                    "GET and HEAD only, to public sites on port 80. Requests and responses travel without TLS and can be read or changed in transit."
                } else {
                    "Off by default. HTTPS and common public TCP CONNECT ports stay available."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun Socks5ForwardingToggle(enabled: Boolean, endpoint: String?, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Switch(
            checked = enabled,
            onCheckedChange = onChange,
            modifier = Modifier.semantics { contentDescription = "Enable SOCKS5 proxy" },
        )
        Column(Modifier.weight(1f)) {
            Text("SOCKS5 proxy (TCP + UDP)", style = MaterialTheme.typography.titleSmall)
            Text(
                when {
                    !enabled -> "Off by default. For apps with their own SOCKS5 settings, including UDP (QUIC and DNS) traffic."
                    endpoint != null -> "On at $endpoint, no authentication. Point the app's SOCKS5 settings at this host and port."
                    else -> "Turning on. The SOCKS5 address appears here once the listener is ready."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SetupAvailability(snapshot: HotspotSnapshot.Active, setupAddressChanged: Boolean) {
    if (setupAddressChanged) {
        Text(
            "Setup address changed. Use the current QR and URL below, then update any saved client address.",
            color = MaterialTheme.colorScheme.error,
        )
    }
    if (!snapshot.setup.setupListenerReady) {
        Text(snapshot.setup.unavailableReason ?: "The local setup page is being prepared.", color = MaterialTheme.colorScheme.error)
    }
    if (!snapshot.setup.proxyReady) {
        Text(
            "The proxy is not ready for forwarding. Keep the manual values below, but do not expect traffic until the session status changes.",
            color = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
private fun PacToggle(enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Switch(
            checked = enabled,
            onCheckedChange = onChange,
            modifier = Modifier.semantics { contentDescription = "Enable PAC automatic setup" },
        )
        Column(Modifier.weight(1f)) {
            Text("Automatic setup with PAC", style = MaterialTheme.typography.titleSmall)
            Text(
                if (enabled) "Available when a client supports local PAC."
                else "Off for this and future sessions. Manual proxy settings remain available.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ManualProxySettings(
    snapshot: HotspotSnapshot.Active,
    setupUrl: String?,
    copyText: (String, String) -> Unit,
) {
    Text("Manual proxy settings", style = MaterialTheme.typography.titleMedium)
    DetailLine("Proxy host", snapshot.proxyHost)
    DetailLine("Port", snapshot.proxyPort.toString())
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CopyButton("Copy host", "Proxy host", snapshot.proxyHost, copyText)
        CopyButton("Copy port", "Proxy port", snapshot.proxyPort.toString(), copyText)
    }
    Text(
        if (snapshot.setup.requireGuestApproval) {
            "Leave proxy authentication off and clear any saved proxy username or password. The owner must approve the first request before the proxy opens an outbound connection. Approval is tied to the guest network address for this session, not a verified device name or MAC address."
        } else {
            "Leave proxy authentication off and clear any saved proxy username or password. Any device on this protected guest Wi-Fi can use the proxy within session limits and destination rules."
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (setupUrl != null) {
        SelectionContainer { Text("Setup page: $setupUrl", style = MaterialTheme.typography.bodySmall) }
        CopyButton("Copy setup address", "Setup page URL", setupUrl, copyText)
    }
}

@Composable
private fun SetupObservations(snapshot: HotspotSnapshot.Active, observations: SetupObservationSnapshot?) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Setup observations", style = MaterialTheme.typography.titleMedium)
        ObservationLine("Setup service ready", if (snapshot.setup.setupListenerReady) "Ready" else "Unavailable")
        ObservationLine("Instructions opened", (observations?.instructionsOpenedCount ?: 0L).toString())
        ObservationLine("PAC requested", (observations?.pacResponseCount ?: 0L).toString())
        ObservationLine("Guest approval", approvalObservation(snapshot))
        ObservationLine("Proxy use", proxyObservation(snapshot))
        Text(
            "These are separate events. A page open or PAC fetch does not mean settings were saved or a browser used the proxy.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SetupInactivityHint(snapshot, observations)
        Text(
            "Browser verification is unavailable without a controlled HTTPS test origin. No verified-browser status is shown.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SetupInactivityHint(snapshot: HotspotSnapshot.Active, observations: SetupObservationSnapshot?) {
    val lastActivity = listOfNotNull(
        observations?.lastInstructionsOpenedElapsedMillis,
        observations?.lastPacResponseElapsedMillis,
    ).maxOrNull()
    val noTraffic = !snapshot.hasExchangedBytes
    val sessionStartedAt = remember(snapshot.sessionId) {
        SystemClock.elapsedRealtime() - snapshot.elapsedMillis
    }
    var hintDue by remember(snapshot.sessionId) { mutableStateOf(false) }
    LaunchedEffect(snapshot.sessionId, lastActivity, noTraffic, snapshot.approvalPending) {
        hintDue = false
        if (!noTraffic || snapshot.approvalPending) return@LaunchedEffect
        val inactiveSince = lastActivity ?: sessionStartedAt
        val inactiveMillis = (SystemClock.elapsedRealtime() - inactiveSince).coerceAtLeast(0L)
        delay((SETUP_INACTIVITY_HINT_MILLIS - inactiveMillis).coerceAtLeast(0L))
        hintDue = true
    }
    if (!noTraffic || snapshot.approvalPending || !hintDue) return
    val message = when {
        lastActivity != null -> "No proxy activity followed setup for 20 seconds. Offer manual setup. A PAC fetch may be cached, blocked, or ignored; this status cannot identify which happened."
        snapshot.peerApproved -> "A device was approved, but no proxy traffic has appeared after 20 seconds. Offer manual setup."
        else -> "No setup or proxy activity has appeared after 20 seconds. Offer the current setup address and manual settings."
    }
    Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.tertiary, fontWeight = FontWeight.Medium)
}

@Composable
private fun ObservationLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        Text(value, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
    }
}

private fun approvalObservation(snapshot: HotspotSnapshot.Active): String = when {
    !snapshot.setup.requireGuestApproval -> "Not required for this session"
    snapshot.approvalPending -> "Waiting for host approval"
    snapshot.peerApproved -> "Approved for this session"
    else -> "No guest request yet"
}

private fun proxyObservation(snapshot: HotspotSnapshot.Active): String = when {
    snapshot.hasExchangedBytes -> "Proxy traffic observed"
    snapshot.activeStreams > 0 -> "HTTPS tunnel open; waiting for bytes"
    else -> "No proxy traffic observed"
}

@Composable
private fun rememberCopyAction(): (String, String) -> Unit {
    val context = LocalContext.current
    return remember(context) {
        { label, text ->
            runCatching {
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                    ?: error("Clipboard is unavailable")
                clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
            }.onSuccess {
                Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
            }.onFailure {
                Toast.makeText(context, "Copy failed. Select the value manually.", Toast.LENGTH_LONG).show()
            }
        }
    }
}

@Composable
private fun CopyButton(label: String, clipLabel: String, value: String, copyText: (String, String) -> Unit) {
    TextButton(onClick = { copyText(clipLabel, value) }) { Text(label) }
}

private const val SETUP_INACTIVITY_HINT_MILLIS = 20_000L
