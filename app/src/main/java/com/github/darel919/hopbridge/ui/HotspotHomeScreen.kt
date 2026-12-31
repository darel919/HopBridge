package com.github.darel919.hopbridge.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import com.github.darel919.hopbridge.hotspot.HotspotCustomizationAvailability
import com.github.darel919.hopbridge.hotspot.HotspotSettings
import com.github.darel919.hopbridge.hotspot.HotspotSnapshot
import com.github.darel919.hopbridge.update.UpdateUiState

data class SetupNotice(
    val title: String,
    val message: String,
    val action: SetupNoticeAction? = null,
)

enum class SetupNoticeAction {
    OpenAppSettings,
    OpenLocationSettings,
    OpenNotificationSettings,
    ConfirmMeteredStart,
    ConfirmMeteredResume,
    OpenSource,
}

@Composable
internal fun HotspotHomeScreen(
    snapshot: HotspotSnapshot,
    updateState: UpdateUiState,
    notice: SetupNotice?,
    keepScreenOn: Boolean,
    idleUplinkLabel: String,
    hotspotSettings: HotspotSettings,
    requireGuestApproval: Boolean,
    rememberHotspotCredentials: Boolean,
    rememberedHotspotCredentialsUnavailable: Boolean,
    customizationAvailability: HotspotCustomizationAvailability,
    onHotspotSettingsChange: (HotspotSettings) -> Unit,
    onRememberHotspotCredentialsChange: (Boolean) -> Unit,
    onRequireGuestApprovalChange: (Boolean) -> Unit,
    onStart: (HotspotSettings, Long?, String?, Boolean) -> Unit,
    onStop: () -> Unit,
    onApprove: () -> Unit,
    onReject: () -> Unit,
    onResume: () -> Unit,
    onPacEnabledChange: (Boolean) -> Unit,
    onPlainHttpForwardingEnabledChange: (Boolean) -> Unit,
    onSocks5ForwardingEnabledChange: (Boolean) -> Unit,
    onKeepScreenOn: (Boolean) -> Unit,
    onDismissNotice: () -> Unit,
    onNoticeAction: (SetupNoticeAction) -> Unit,
    onCheckUpdates: () -> Unit,
    onDownloadMeteredUpdate: () -> Unit,
    onInstallUpdate: (UpdateUiState) -> Unit,
    onExportDiagnostics: (Map<String, Long>) -> Unit,
) {
    val active = snapshot as? HotspotSnapshot.Active
    var showSettings by remember { mutableStateOf(false) }
    var showUpdates by remember { mutableStateOf(false) }
    var showDiagnostics by rememberSaveable { mutableStateOf(false) }
    var previousSetupUrl by remember { mutableStateOf<String?>(null) }
    var previousSetupSession by remember { mutableStateOf<Long?>(null) }
    var changedSetupUrl by remember { mutableStateOf<String?>(null) }
    var limitEnabled by rememberSaveable { mutableStateOf(false) }
    var limitGigabytes by rememberSaveable { mutableStateOf(1f) }
    var verificationEnabled by rememberSaveable { mutableStateOf(false) }
    var verificationEndpoint by rememberSaveable { mutableStateOf("") }
    var showAdvancedOptions by rememberSaveable { mutableStateOf(false) }
    var endpointInvalid by rememberSaveable { mutableStateOf(false) }
    var showEndpointErrorDialog by rememberSaveable { mutableStateOf(false) }
    val endpointFocusRequester = remember { FocusRequester() }
    LaunchedEffect(active?.sessionId, active?.setup?.generation, active?.setup?.setupUrl) {
        val currentSetupUrl = active?.setup?.setupUrl ?: return@LaunchedEffect
        if (previousSetupSession != active.sessionId) {
            changedSetupUrl = currentSetupUrl.takeIf { previousSetupUrl != null && previousSetupUrl != it }
            previousSetupSession = active.sessionId
            previousSetupUrl = currentSetupUrl
            return@LaunchedEffect
        }
        if (previousSetupUrl != null && previousSetupUrl != currentSetupUrl) changedSetupUrl = currentSetupUrl
        previousSetupUrl = currentSetupUrl
    }
    LaunchedEffect(showEndpointErrorDialog, endpointInvalid) {
        if (!showEndpointErrorDialog && endpointInvalid) endpointFocusRequester.requestFocus()
    }
    val startWithOptions = {
        val endpoint = verificationEndpoint.trim()
        if (verificationEnabled && !isValidVerificationEndpoint(endpoint)) {
            endpointInvalid = true
            showAdvancedOptions = true
            showSettings = true
            showEndpointErrorDialog = true
        } else {
            val limit = if (limitEnabled) (limitGigabytes * 1_000_000_000L).toLong() else null
            onStart(hotspotSettings, limit, endpoint.takeIf { verificationEnabled }, requireGuestApproval)
        }
    }
    HomeSessionLayout(
        snapshot = snapshot,
        idleUplinkLabel = idleUplinkLabel,
        hotspotSettings = hotspotSettings,
        customizationAvailability = customizationAvailability,
        pendingApproval = active?.approvalPending == true,
        startWithOptions = startWithOptions,
        onStop = onStop,
        onResume = onResume,
        onSettings = { showSettings = true },
        onUpdates = { showUpdates = true },
        onDetails = { showDiagnostics = true },
        onSource = { onNoticeAction(SetupNoticeAction.OpenSource) },
        onPacEnabledChange = onPacEnabledChange,
        onPlainHttpForwardingEnabledChange = onPlainHttpForwardingEnabledChange,
        onSocks5ForwardingEnabledChange = onSocks5ForwardingEnabledChange,
        onApprove = onApprove,
        onReject = onReject,
        setupAddressChanged = changedSetupUrl == active?.setup?.setupUrl && active?.setup?.setupUrl != null,
    )
    HomeDialogLayer(
        snapshot = snapshot,
        updateState = updateState,
        notice = notice,
        hotspotSettings = hotspotSettings,
        requireGuestApproval = requireGuestApproval,
        rememberHotspotCredentials = rememberHotspotCredentials,
        rememberedHotspotCredentialsUnavailable = rememberedHotspotCredentialsUnavailable,
        customizationAvailability = customizationAvailability,
        keepScreenOn = keepScreenOn,
        showSettings = showSettings,
        showUpdates = showUpdates,
        showDiagnostics = showDiagnostics,
        showEndpointErrorDialog = showEndpointErrorDialog,
        showAdvancedOptions = showAdvancedOptions,
        limitEnabled = limitEnabled,
        limitGigabytes = limitGigabytes,
        verificationEnabled = verificationEnabled,
        verificationEndpoint = verificationEndpoint,
        endpointInvalid = endpointInvalid,
        endpointFocusRequester = endpointFocusRequester,
        onHotspotSettingsChange = onHotspotSettingsChange,
        onRememberHotspotCredentialsChange = onRememberHotspotCredentialsChange,
        onRequireGuestApprovalChange = onRequireGuestApprovalChange,
        onKeepScreenOn = onKeepScreenOn,
        onAdvancedOptionsChange = { showAdvancedOptions = it },
        onLimitEnabled = { limitEnabled = it },
        onLimitGigabytes = { limitGigabytes = it },
        onVerificationEnabled = { verificationEnabled = it },
        onVerificationEndpoint = { verificationEndpoint = it },
        onEndpointInvalidChange = { endpointInvalid = it },
        onCheckUpdates = onCheckUpdates,
        onDownloadMeteredUpdate = onDownloadMeteredUpdate,
        onInstallUpdate = onInstallUpdate,
        onDismissNotice = onDismissNotice,
        onNoticeAction = onNoticeAction,
        onDismissSettings = { showSettings = false },
        onDismissUpdates = { showUpdates = false },
        onDismissDiagnostics = { showDiagnostics = false },
        onDismissEndpointError = { showEndpointErrorDialog = false },
        onExportDiagnostics = onExportDiagnostics,
    )
}
