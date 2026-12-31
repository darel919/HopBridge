package com.github.darel919.hopbridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.github.darel919.hopbridge.hotspot.HotspotCustomizationAvailability
import com.github.darel919.hopbridge.hotspot.HotspotSettings
import com.github.darel919.hopbridge.hotspot.HotspotSnapshot

@Composable
internal fun HomeSessionLayout(
    snapshot: HotspotSnapshot,
    idleUplinkLabel: String,
    hotspotSettings: HotspotSettings,
    customizationAvailability: HotspotCustomizationAvailability,
    pendingApproval: Boolean,
    startWithOptions: () -> Unit,
    onStop: () -> Unit,
    onResume: () -> Unit,
    onSettings: () -> Unit,
    onUpdates: () -> Unit,
    onDetails: () -> Unit,
    onSource: () -> Unit,
    onPacEnabledChange: (Boolean) -> Unit,
    onPlainHttpForwardingEnabledChange: (Boolean) -> Unit,
    onSocks5ForwardingEnabledChange: (Boolean) -> Unit,
    onApprove: () -> Unit,
    onReject: () -> Unit,
    setupAddressChanged: Boolean,
) {
    Scaffold(
        bottomBar = {
            ActionBar(
                snapshot = snapshot,
                pendingApproval = pendingApproval,
                onStart = startWithOptions,
                onStop = onStop,
                onResume = onResume,
            )
        },
    ) { contentPadding ->
        HomeSessionContent(
            snapshot = snapshot,
            idleUplinkLabel = idleUplinkLabel,
            hotspotSettings = hotspotSettings,
            customizationAvailability = customizationAvailability,
            onSettings = onSettings,
            onUpdates = onUpdates,
            onDetails = onDetails,
            onSource = onSource,
            onPacEnabledChange = onPacEnabledChange,
            onPlainHttpForwardingEnabledChange = onPlainHttpForwardingEnabledChange,
            onSocks5ForwardingEnabledChange = onSocks5ForwardingEnabledChange,
            onApprove = onApprove,
            onReject = onReject,
            setupAddressChanged = setupAddressChanged,
            modifier = Modifier.fillMaxSize().padding(contentPadding),
        )
    }
}

@Composable
private fun HomeSessionContent(
    snapshot: HotspotSnapshot,
    idleUplinkLabel: String,
    hotspotSettings: HotspotSettings,
    customizationAvailability: HotspotCustomizationAvailability,
    onSettings: () -> Unit,
    onUpdates: () -> Unit,
    onDetails: () -> Unit,
    onSource: () -> Unit,
    onPacEnabledChange: (Boolean) -> Unit,
    onPlainHttpForwardingEnabledChange: (Boolean) -> Unit,
    onSocks5ForwardingEnabledChange: (Boolean) -> Unit,
    onApprove: () -> Unit,
    onReject: () -> Unit,
    setupAddressChanged: Boolean,
    modifier: Modifier,
) {
    val active = snapshot as? HotspotSnapshot.Active
    val paused = snapshot as? HotspotSnapshot.Paused
    BoxWithConstraints(modifier) {
        val wide = maxWidth >= 840.dp && androidx.compose.ui.platform.LocalDensity.current.fontScale < 1.3f
        val diagnosticsAvailable = snapshot is HotspotSnapshot.Active ||
            snapshot is HotspotSnapshot.Paused || snapshot is HotspotSnapshot.Finished
        Column(
            Modifier.fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = if (wide) 32.dp else 20.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            HomeHeader(diagnosticsAvailable, onSettings, onUpdates, onDetails, onSource)
            SessionStatusCard(snapshot, idleUplinkLabel)
            when {
                active != null -> ActiveSessionContent(
                    active,
                    wide,
                    setupAddressChanged,
                    onPacEnabledChange,
                    onPlainHttpForwardingEnabledChange,
                    onSocks5ForwardingEnabledChange,
                    onApprove,
                    onReject,
                )
                paused != null -> PausedSessionContent(paused, wide)
                snapshot is HotspotSnapshot.Finished -> FinishedPanel(snapshot)
                snapshot is HotspotSnapshot.Failed -> {
                    HotspotSettingsSummary(hotspotSettings, customizationAvailability, onSettings)
                }
                snapshot is HotspotSnapshot.Idle -> HotspotSettingsSummary(hotspotSettings, customizationAvailability, onSettings)
                snapshot == HotspotSnapshot.Starting -> Unit
            }
            TrafficHistoryPanel(active?.usageSessionId ?: paused?.usageSessionId)
        }
    }
}

@Composable
private fun ActiveSessionContent(
    active: HotspotSnapshot.Active,
    wide: Boolean,
    setupAddressChanged: Boolean,
    onPacEnabledChange: (Boolean) -> Unit,
    onPlainHttpForwardingEnabledChange: (Boolean) -> Unit,
    onSocks5ForwardingEnabledChange: (Boolean) -> Unit,
    onApprove: () -> Unit,
    onReject: () -> Unit,
) {
    if (wide) {
        Row(horizontalArrangement = Arrangement.spacedBy(22.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                if (active.approvalPending) ApprovalPanel(active.approvalAgeMillis, onApprove, onReject)
                SessionMetricsPanel(active)
            }
            Column(Modifier.weight(1.15f), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                SetupAndQrPanel(active, setupAddressChanged, onPacEnabledChange, onPlainHttpForwardingEnabledChange, onSocks5ForwardingEnabledChange)
            }
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
            if (active.approvalPending) ApprovalPanel(active.approvalAgeMillis, onApprove, onReject)
            SetupAndQrPanel(active, setupAddressChanged, onPacEnabledChange, onPlainHttpForwardingEnabledChange, onSocks5ForwardingEnabledChange)
            SessionMetricsPanel(active)
        }
    }
}

@Composable
private fun PausedSessionContent(snapshot: HotspotSnapshot.Paused, wide: Boolean) {
    if (wide) {
        Row(horizontalArrangement = Arrangement.spacedBy(22.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                PausedPanel(snapshot)
                ClientSetupGuide(snapshot.helpUrl)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                HotspotReservationCard(snapshot.ssid, snapshot.passphrase, snapshot.accessMode)
                PausedTrafficPanel(snapshot)
            }
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
            PausedPanel(snapshot)
            HotspotReservationCard(snapshot.ssid, snapshot.passphrase, snapshot.accessMode)
            PausedTrafficPanel(snapshot)
            ClientSetupGuide(snapshot.helpUrl)
        }
    }
}
