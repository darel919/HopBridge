package com.github.darel919.net2share.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.github.darel919.net2share.hotspot.HotspotSnapshot
import com.github.darel919.net2share.update.UpdateUiState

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
    onStart: (Long?, String?) -> Unit,
    onStop: () -> Unit,
    onApprove: () -> Unit,
    onReject: () -> Unit,
    onResume: () -> Unit,
    onPacEnabledChange: (Boolean) -> Unit,
    onKeepScreenOn: (Boolean) -> Unit,
    onDismissNotice: () -> Unit,
    onNoticeAction: (SetupNoticeAction) -> Unit,
    onCheckUpdates: () -> Unit,
    onDownloadMeteredUpdate: () -> Unit,
    onInstallUpdate: (UpdateUiState) -> Unit,
    onExportDiagnostics: (Map<String, Long>) -> Unit,
) {
    val active = snapshot as? HotspotSnapshot.Active
    val paused = snapshot as? HotspotSnapshot.Paused
    var previousSetupUrl by remember { mutableStateOf<String?>(null) }
    var previousSetupSession by remember { mutableStateOf<Long?>(null) }
    var changedSetupUrl by remember { mutableStateOf<String?>(null) }
    var collapsedSetupSession by remember { mutableStateOf<Long?>(null) }
    var expandedSetupSession by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(active?.sessionId, active?.setup?.generation, active?.setup?.setupUrl) {
        val currentSetupUrl = active?.setup?.setupUrl ?: return@LaunchedEffect
        if (previousSetupSession != active.sessionId) {
            changedSetupUrl = currentSetupUrl.takeIf { previousSetupUrl != null && previousSetupUrl != it }
            previousSetupSession = active.sessionId
            previousSetupUrl = currentSetupUrl
            return@LaunchedEffect
        }
        val previous = previousSetupUrl
        if (previous != null && previous != currentSetupUrl) changedSetupUrl = currentSetupUrl
        previousSetupUrl = currentSetupUrl
    }
    LaunchedEffect(active?.sessionId, active?.peerApproved, active?.activeStreams, active?.bytesToInternet, active?.bytesFromInternet) {
        val current = active ?: return@LaunchedEffect
        if (current.hasExchangedBytes) collapsedSetupSession = current.sessionId
    }
    var showDiagnostics by remember(active?.sessionId ?: paused?.sessionId) { mutableStateOf(false) }
    var dismissedApprovalSession by remember { mutableStateOf<Long?>(null) }
    var limitEnabled by rememberSaveable { mutableStateOf(false) }
    var limitGigabytes by rememberSaveable { mutableStateOf(1f) }
    var verificationEnabled by rememberSaveable { mutableStateOf(false) }
    var verificationEndpoint by rememberSaveable { mutableStateOf("") }
    var showAdvancedOptions by rememberSaveable { mutableStateOf(false) }
    var endpointInvalid by rememberSaveable { mutableStateOf(false) }
    var showEndpointErrorDialog by rememberSaveable { mutableStateOf(false) }
    val endpointFocusRequester = remember { FocusRequester() }
    LaunchedEffect(showEndpointErrorDialog, endpointInvalid) {
        if (!showEndpointErrorDialog && endpointInvalid) endpointFocusRequester.requestFocus()
    }
    val byteLimit = if (limitEnabled) (limitGigabytes * 1_000_000_000L).toLong() else null
    val startWithOptions = {
        val endpoint = verificationEndpoint.trim()
        if (verificationEnabled && !isValidVerificationEndpoint(endpoint)) {
            endpointInvalid = true
            showAdvancedOptions = true
            showEndpointErrorDialog = true
        } else {
            onStart(byteLimit, endpoint.takeIf { verificationEnabled })
        }
    }
    val pendingApproval = active?.approvalPending == true && dismissedApprovalSession != active.sessionId

    Scaffold(
        bottomBar = {
            ActionBar(
                snapshot = snapshot,
                onStart = startWithOptions,
                onStop = onStop,
                onResume = onResume,
            )
        },
    ) { contentPadding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(contentPadding),
        ) {
            val wide = maxWidth >= 840.dp && androidx.compose.ui.platform.LocalDensity.current.fontScale < 1.3f
            if (wide && active != null) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 32.dp, vertical = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(28.dp),
                ) {
                    Column(Modifier.weight(0.9f), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                        Header(onSource = { onNoticeAction(SetupNoticeAction.OpenSource) })
                        UpdatePanel(updateState, snapshot, onCheckUpdates, onDownloadMeteredUpdate, onInstallUpdate)
                        StatusPanel(snapshot, idleUplinkLabel)
                        SessionMetricsPanel(active, onShowDiagnostics = { showDiagnostics = true })
                        KeepScreenOnControl(keepScreenOn, onKeepScreenOn)
                    }
                    Column(Modifier.weight(1.1f), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                        if (active.sessionId == collapsedSetupSession && active.sessionId != expandedSetupSession) {
                            SetupAgainPanel(onShowSetup = { expandedSetupSession = active.sessionId })
                        } else {
                            SetupAndQrPanel(
                                snapshot = active,
                                setupAddressChanged = changedSetupUrl == active.setup.setupUrl && active.setup.setupUrl != null,
                                onPacEnabledChange = onPacEnabledChange,
                            )
                        }
                        if (active.approvalPending && dismissedApprovalSession == active.sessionId) {
                            ApprovalPanel(active.approvalAgeMillis, onApprove, onReject)
                        }
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    Header(onSource = { onNoticeAction(SetupNoticeAction.OpenSource) })
                    StatusPanel(snapshot, idleUplinkLabel)
                    UpdatePanel(updateState, snapshot, onCheckUpdates, onDownloadMeteredUpdate, onInstallUpdate)
                    when {
                        active != null -> {
                            if (active.sessionId == collapsedSetupSession && active.sessionId != expandedSetupSession) {
                                SetupAgainPanel(onShowSetup = { expandedSetupSession = active.sessionId })
                            } else {
                                SetupAndQrPanel(
                                    snapshot = active,
                                    setupAddressChanged = changedSetupUrl == active.setup.setupUrl && active.setup.setupUrl != null,
                                    onPacEnabledChange = onPacEnabledChange,
                                )
                            }
                            if (active.approvalPending && dismissedApprovalSession == active.sessionId) {
                                ApprovalPanel(active.approvalAgeMillis, onApprove, onReject)
                            }
                            SessionMetricsPanel(active, onShowDiagnostics = { showDiagnostics = true })
                        }
                        paused != null -> {
                            PausedPanel(paused)
                            ClientSetupGuide(paused.helpUrl)
                            DiagnosticsButton(paused.diagnostics.counts, onShow = { showDiagnostics = true })
                        }
                        snapshot is HotspotSnapshot.Finished -> FinishedPanel(snapshot) { showDiagnostics = true }
                        snapshot is HotspotSnapshot.Failed -> FailurePanel(snapshot.message)
                    }
                    if (snapshot is HotspotSnapshot.Idle || snapshot is HotspotSnapshot.Failed || snapshot is HotspotSnapshot.Finished) {
                        IdleGuidance(
                            showAdvanced = showAdvancedOptions,
                            onAdvancedChange = { showAdvancedOptions = it },
                            limitEnabled = limitEnabled,
                            limitGigabytes = limitGigabytes,
                            onLimitEnabled = { limitEnabled = it },
                            onLimitGigabytes = { limitGigabytes = it },
                            verificationEnabled = verificationEnabled,
                            verificationEndpoint = verificationEndpoint,
                            endpointInvalid = endpointInvalid,
                            onEndpointInvalidChange = { endpointInvalid = it },
                            endpointFocusRequester = endpointFocusRequester,
                            onVerificationEnabled = { verificationEnabled = it },
                            onVerificationEndpoint = { verificationEndpoint = it },
                        )
                    }
                    KeepScreenOnControl(keepScreenOn, onKeepScreenOn)
                }
            }
        }
    }

    if (pendingApproval && active != null) {
        AlertDialog(
            onDismissRequest = { dismissedApprovalSession = active.sessionId },
            title = { Text("Approve one device?") },
            text = {
                val ageSeconds = ((active.approvalAgeMillis ?: 0L) / 1_000L).coerceAtLeast(0L)
                Text("Request seen ${ageSeconds}s ago. The device entered this session’s proxy password. Approving allows one device to open public HTTPS connections until it disconnects or its approval expires.")
            },
            confirmButton = {
                Button(onClick = {
                    dismissedApprovalSession = active.sessionId
                    onApprove()
                }) { Text("Allow once") }
            },
            dismissButton = {
                TextButton(onClick = {
                    dismissedApprovalSession = active.sessionId
                    onReject()
                }) { Text("Reject") }
            },
        )
    }
    if (notice != null) SetupNoticeDialog(notice, onDismissNotice, onNoticeAction)
    if (showEndpointErrorDialog) {
        AlertDialog(
            onDismissRequest = {
                showEndpointErrorDialog = false
            },
            title = { Text("Enter an HTTPS endpoint") },
            text = { Text("Use a public HTTPS URL controlled by you or your operator. The app will reject private destinations and does not verify an exit-node policy.") },
            confirmButton = {
                TextButton(onClick = {
                    showEndpointErrorDialog = false
                }) { Text("Review URL") }
            },
        )
    }
    if (showDiagnostics) {
        val diagnostics = active?.diagnostics ?: paused?.diagnostics ?: (snapshot as? HotspotSnapshot.Finished)?.diagnostics
        val counts = diagnostics?.counts.orEmpty()
        DiagnosticsDialog(
            counts = counts,
            onExport = {
                onExportDiagnostics(counts)
                showDiagnostics = false
            },
            onDismiss = { showDiagnostics = false },
        )
    }
}
