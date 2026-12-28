package com.github.darel919.net2share.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.unit.dp
import com.github.darel919.net2share.hotspot.HotspotCustomizationAvailability
import com.github.darel919.net2share.hotspot.HotspotSettings
import com.github.darel919.net2share.hotspot.HotspotSnapshot
import com.github.darel919.net2share.update.UpdateUiState

@Composable
internal fun HomeDialogLayer(
    snapshot: HotspotSnapshot,
    updateState: UpdateUiState,
    notice: SetupNotice?,
    hotspotSettings: HotspotSettings,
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
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Settings") },
        text = {
            Column(
                Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                when {
                    active != null -> HotspotReservationCard(active.ssid, active.passphrase)
                    paused != null -> HotspotReservationCard(paused.ssid, paused.passphrase)
                    else -> HotspotSettingsCard(hotspotSettings, customizationAvailability, onHotspotSettingsChange)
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
