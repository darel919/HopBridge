package com.github.darel919.hopbridge.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.github.darel919.hopbridge.hotspot.HotspotCustomizationAvailability
import com.github.darel919.hopbridge.hotspot.HotspotSettings
import com.github.darel919.hopbridge.hotspot.HotspotSettingsValidation
import com.github.darel919.hopbridge.hotspot.HotspotSettingsValidator
import com.github.darel919.hopbridge.hotspot.HotspotSnapshot
import com.github.darel919.hopbridge.update.UpdateUiState

@Composable
internal fun HomeDialogLayer(
    snapshot: HotspotSnapshot,
    updateState: UpdateUiState,
    notice: SetupNotice?,
    hotspotSettings: HotspotSettings,
    requireGuestApproval: Boolean,
    rememberHotspotCredentials: Boolean,
    rememberedHotspotCredentialsUnavailable: Boolean,
    customizationAvailability: HotspotCustomizationAvailability,
    keepScreenOn: Boolean,
    showSettings: Boolean,
    showUpdates: Boolean,
    showDiagnostics: Boolean,
    showEndpointErrorDialog: Boolean,
    showAdvancedOptions: Boolean,
    limitEnabled: Boolean,
    limitGigabytes: Float,
    verificationEnabled: Boolean,
    verificationEndpoint: String,
    endpointInvalid: Boolean,
    endpointFocusRequester: FocusRequester,
    onHotspotSettingsChange: (HotspotSettings) -> Unit,
    onRememberHotspotCredentialsChange: (Boolean) -> Unit,
    onRequireGuestApprovalChange: (Boolean) -> Unit,
    onKeepScreenOn: (Boolean) -> Unit,
    onAdvancedOptionsChange: (Boolean) -> Unit,
    onLimitEnabled: (Boolean) -> Unit,
    onLimitGigabytes: (Float) -> Unit,
    onVerificationEnabled: (Boolean) -> Unit,
    onVerificationEndpoint: (String) -> Unit,
    onEndpointInvalidChange: (Boolean) -> Unit,
    onCheckUpdates: () -> Unit,
    onDownloadMeteredUpdate: () -> Unit,
    onInstallUpdate: (UpdateUiState) -> Unit,
    onDismissNotice: () -> Unit,
    onNoticeAction: (SetupNoticeAction) -> Unit,
    onDismissSettings: () -> Unit,
    onDismissUpdates: () -> Unit,
    onDismissDiagnostics: () -> Unit,
    onDismissEndpointError: () -> Unit,
    onExportDiagnostics: (Map<String, Long>) -> Unit,
) {
    if (showSettings) SettingsDialog(
        snapshot,
        hotspotSettings,
        requireGuestApproval,
        rememberHotspotCredentials,
        rememberedHotspotCredentialsUnavailable,
        customizationAvailability,
        keepScreenOn,
        showAdvancedOptions,
        limitEnabled,
        limitGigabytes,
        verificationEnabled,
        verificationEndpoint,
        endpointInvalid,
        endpointFocusRequester,
        onHotspotSettingsChange,
        onRememberHotspotCredentialsChange,
        onRequireGuestApprovalChange,
        onKeepScreenOn,
        onAdvancedOptionsChange,
        onLimitEnabled,
        onLimitGigabytes,
        onVerificationEnabled,
        onVerificationEndpoint,
        onEndpointInvalidChange,
        onDismissSettings,
    )
    if (showUpdates) UpdateDialog(updateState, snapshot, onCheckUpdates, onDownloadMeteredUpdate, onInstallUpdate, onDismissUpdates)
    if (notice != null) SetupNoticeDialog(notice, onDismissNotice, onNoticeAction)
    if (showEndpointErrorDialog) EndpointErrorDialog(onDismissEndpointError)
    val diagnostics = when (snapshot) {
        is HotspotSnapshot.Active -> snapshot.diagnostics
        is HotspotSnapshot.Paused -> snapshot.diagnostics
        is HotspotSnapshot.Finished -> snapshot.diagnostics
        else -> null
    }
    if (showDiagnostics && diagnostics != null) {
        DiagnosticsDialog(
            counts = diagnostics.counts,
            onExport = {
                onExportDiagnostics(diagnostics.counts)
                onDismissDiagnostics()
            },
            onDismiss = onDismissDiagnostics,
        )
    }
}

@Composable
private fun SettingsDialog(
    snapshot: HotspotSnapshot,
    hotspotSettings: HotspotSettings,
    requireGuestApproval: Boolean,
    rememberHotspotCredentials: Boolean,
    rememberedHotspotCredentialsUnavailable: Boolean,
    customizationAvailability: HotspotCustomizationAvailability,
    keepScreenOn: Boolean,
    showAdvancedOptions: Boolean,
    limitEnabled: Boolean,
    limitGigabytes: Float,
    verificationEnabled: Boolean,
    verificationEndpoint: String,
    endpointInvalid: Boolean,
    endpointFocusRequester: FocusRequester,
    onHotspotSettingsChange: (HotspotSettings) -> Unit,
    onRememberHotspotCredentialsChange: (Boolean) -> Unit,
    onRequireGuestApprovalChange: (Boolean) -> Unit,
    onKeepScreenOn: (Boolean) -> Unit,
    onAdvancedOptionsChange: (Boolean) -> Unit,
    onLimitEnabled: (Boolean) -> Unit,
    onLimitGigabytes: (Float) -> Unit,
    onVerificationEnabled: (Boolean) -> Unit,
    onVerificationEndpoint: (String) -> Unit,
    onEndpointInvalidChange: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val active = snapshot as? HotspotSnapshot.Active
    val paused = snapshot as? HotspotSnapshot.Paused
    val validCustomCredentials = HotspotSettingsValidator.validate(hotspotSettings) is HotspotSettingsValidation.Custom
    val confirmedCustomSession = active?.customCredentialsConfirmed == true || paused?.customCredentialsConfirmed == true
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Settings") },
        text = {
            Column(
                Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                when {
                    active != null -> HotspotReservationCard(active.ssid, active.passphrase, active.accessMode)
                    paused != null -> HotspotReservationCard(paused.ssid, paused.passphrase, paused.accessMode)
                    else -> HotspotSettingsCard(hotspotSettings, customizationAvailability, onHotspotSettingsChange)
                }
                if (!snapshot.hasStoppableSession) SystemHotspotShortcut()
                RequireGuestApprovalControl(
                    enabled = requireGuestApproval,
                    sessionRunning = snapshot.hasStoppableSession,
                    onChange = onRequireGuestApprovalChange,
                )
                if (customizationAvailability.available || rememberHotspotCredentials || rememberedHotspotCredentialsUnavailable || confirmedCustomSession) {
                    RememberHotspotCredentialsControl(
                        enabled = rememberHotspotCredentials,
                        canEnable = rememberHotspotCredentials || validCustomCredentials || confirmedCustomSession,
                        storeUnavailable = rememberedHotspotCredentialsUnavailable,
                        onChange = onRememberHotspotCredentialsChange,
                    )
                }
                active?.setup?.pacUrl?.let { pacUrl ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Current live PAC URL", style = MaterialTheme.typography.labelMedium)
                        SelectionContainer { Text(pacUrl, style = MaterialTheme.typography.bodySmall) }
                        Text(
                            "Reconnect with this session’s PAC URL. Saved Wi-Fi details do not restore an older PAC address. Guest approval follows the setting selected before this session started.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (snapshot == HotspotSnapshot.Idle || snapshot is HotspotSnapshot.Failed || snapshot is HotspotSnapshot.Finished) {
                    IdleGuidance(
                        showAdvanced = showAdvancedOptions,
                        onAdvancedChange = onAdvancedOptionsChange,
                        limitEnabled = limitEnabled,
                        limitGigabytes = limitGigabytes,
                        onLimitEnabled = onLimitEnabled,
                        onLimitGigabytes = onLimitGigabytes,
                        verificationEnabled = verificationEnabled,
                        verificationEndpoint = verificationEndpoint,
                        endpointInvalid = endpointInvalid,
                        onEndpointInvalidChange = onEndpointInvalidChange,
                        endpointFocusRequester = endpointFocusRequester,
                        onVerificationEnabled = onVerificationEnabled,
                        onVerificationEndpoint = onVerificationEndpoint,
                    )
                }
                KeepScreenOnControl(keepScreenOn, onKeepScreenOn)
            }
        },
        confirmButton = {
            if (snapshot == HotspotSnapshot.Idle || snapshot is HotspotSnapshot.Failed || snapshot is HotspotSnapshot.Finished) {
                Button(onClick = onDismiss) { Text("Done") }
            } else {
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        },
    )
}

@Composable
private fun RequireGuestApprovalControl(
    enabled: Boolean,
    sessionRunning: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Switch(
            checked = enabled,
            onCheckedChange = onChange,
            modifier = Modifier.semantics { contentDescription = "Require guest approval for the next session" },
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Require guest approval")
            Text(
                if (sessionRunning) {
                    "Applies to the next session. Stop sharing before changing this setting."
                } else if (enabled) {
                    "On for the next session. Only one guest network address can be approved at a time."
                } else {
                    "Off by default. Any device on the protected guest Wi-Fi can use the proxy within session limits."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun RememberHotspotCredentialsControl(
    enabled: Boolean,
    canEnable: Boolean,
    storeUnavailable: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Switch(
            checked = enabled,
            enabled = canEnable,
            onCheckedChange = onChange,
            modifier = Modifier.semantics { contentDescription = "Remember Wi-Fi name and password on this host only" },
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Remember Wi-Fi name and password on this host only")
            Text(
                if (storeUnavailable) {
                    "Saved details cannot be used on this device right now. Turn off remembering to remove them. Sharing never starts automatically."
                } else if (enabled) {
                    "Android Keystore encryption protects the saved details. The active reservation stays unchanged, and sharing never starts automatically."
                } else {
                    "After Android confirms a custom reservation, HopBridge saves its actual details here. Sharing never starts automatically."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun UpdateDialog(
    updateState: UpdateUiState,
    snapshot: HotspotSnapshot,
    onCheckUpdates: () -> Unit,
    onDownloadMeteredUpdate: () -> Unit,
    onInstallUpdate: (UpdateUiState) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("App updates") },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
                UpdatePanel(updateState, snapshot, onCheckUpdates, onDownloadMeteredUpdate, onInstallUpdate)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun EndpointErrorDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Enter an HTTPS endpoint") },
        text = { Text("Use a public HTTPS URL controlled by you or your operator. The app will reject private destinations and does not verify an exit-node policy.") },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Review URL") } },
    )
}

@Composable
private fun SystemHotspotShortcut() {
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("System hotspot", style = MaterialTheme.typography.titleSmall)
        Text(
            "Use Personal hotspot for apps that need direct internet. Wi-Fi sharing depends on your device. Check the guest’s public IP if you need the host VPN.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(onClick = {
            try {
                context.startActivity(Intent("android.settings.TETHER_SETTINGS"))
            } catch (_: ActivityNotFoundException) {
                context.startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }) {
            Text("Open hotspot settings")
        }
    }
}
