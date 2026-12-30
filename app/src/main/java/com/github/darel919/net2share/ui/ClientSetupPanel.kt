package com.github.darel919.net2share.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun ClientSetupGuide(helpUrl: String) {
    var selected by remember { mutableStateOf(ClientGuide.Android) }
    var expanded by remember { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Set up and restore a client", style = MaterialTheme.typography.titleLarge)
            Box {
                OutlinedButton(onClick = { expanded = true }) { Text(selected.label) }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    ClientGuide.entries.forEach { item ->
                        DropdownMenuItem(
                            text = { Text(item.label) },
                            onClick = {
                                selected = item
                                expanded = false
                            },
                        )
                    }
                }
            }
            Text("Before joining", style = MaterialTheme.typography.titleSmall)
            Text(selected.setup, style = MaterialTheme.typography.bodyMedium)
            Text("After joining", style = MaterialTheme.typography.titleSmall)
            Text(selected.restore, style = MaterialTheme.typography.bodyMedium)
            Text(
                "A Wi-Fi QR code fills network credentials only. Apps that ignore explicit proxy settings may not use this relay. Managed settings can block changes.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SelectionContainer {
                Text("Open this offline guide on the client: $helpUrl", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

private data class ClientGuide(
    val label: String,
    val setup: String,
    val restore: String,
) {
    companion object {
        val Android = ClientGuide(
            "Android",
            "Join the Wi-Fi network. Open that network’s details, choose Edit, set Proxy to Manual, and enter the host and port. Enter username net2share and the eight-digit proxy PIN if requested.",
            "Open the same network details and set Proxy to None. Check any browser-specific proxy setting too.",
        )
        val Apple = ClientGuide(
            "iPhone and iPad",
            "Join the network. Open its ⓘ details, choose Configure Proxy, then Manual. Enter the proxy host and port, enable Authentication, and use username net2share with the eight-digit proxy PIN shown on the tablet. The Wi-Fi password is only for joining the network. If Automatic keeps asking for credentials, use this Manual setup.",
            "Open the network’s Configure Proxy setting and select Off.",
        )
        val Windows = ClientGuide(
            "Windows",
            "Join the network. In Settings, open Network & internet, then Proxy. Record current values before enabling Manual proxy setup. Enter the host, port and authentication values if supported by the selected client.",
            "In Network & internet → Proxy, turn off Manual proxy setup or restore the values you recorded. The Windows setting may affect multiple apps.",
        )
        val MacLinux = ClientGuide(
            "macOS and Linux",
            "Join the network. Open the active network service or desktop proxy controls, select a manual HTTP proxy and enter the host, port and authentication values.",
            "Open the same service’s proxy panel and restore the values you recorded before joining.",
        )
        val ChromeOther = ClientGuide(
            "ChromeOS and other devices",
            "Join the network, then check whether the device offers editable HTTP proxy settings and authentication. Wi-Fi association alone does not send traffic through net2share.",
            "Restore the earlier proxy setting in network settings. Managed devices may block changes.",
        )
        val entries = listOf(Android, Apple, Windows, MacLinux, ChromeOther)
    }
}
