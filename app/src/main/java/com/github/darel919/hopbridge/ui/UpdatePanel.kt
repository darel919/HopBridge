package com.github.darel919.hopbridge.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import com.github.darel919.hopbridge.hotspot.HotspotSnapshot
import com.github.darel919.hopbridge.update.UpdateStatus
import com.github.darel919.hopbridge.update.UpdateUiState
import java.util.Locale

@Composable
internal fun UpdatePanel(
    state: UpdateUiState,
    snapshot: HotspotSnapshot,
    onCheck: () -> Unit,
    onDownloadMetered: () -> Unit,
    onInstall: (UpdateUiState) -> Unit,
) {
    var dismissedUpdateVersion by remember { mutableStateOf<String?>(null) }
    var dismissedMeteredVersion by remember { mutableStateOf<String?>(null) }
    val canInstall = snapshot == HotspotSnapshot.Idle || snapshot is HotspotSnapshot.Finished
    val updatePromptVisible = state.status == UpdateStatus.READY && state.versionName != dismissedUpdateVersion
    val meteredPromptVisible = state.status == UpdateStatus.METERED_CONSENT && state.versionName != dismissedMeteredVersion

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Updates", style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = onCheck) { Text("Check now") }
            }
            UpdateStatusText(state, canInstall)
            if (state.status == UpdateStatus.METERED_CONSENT) {
                Button(onClick = onDownloadMetered) { Text("Download on metered data") }
            }
            if (state.status == UpdateStatus.READY) {
                Button(onClick = { onInstall(state) }, enabled = canInstall) { Text("Install update") }
                if (!canInstall) Text("Stop sharing before installing this update.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    if (updatePromptVisible && state.versionName != null) {
        AlertDialog(
            onDismissRequest = { dismissedUpdateVersion = state.versionName },
            title = { Text("Update ready") },
            text = { UpdateDetails(state) },
            confirmButton = {
                TextButton(enabled = canInstall, onClick = {
                    dismissedUpdateVersion = state.versionName
                    onInstall(state)
                }) { Text("Install now") }
            },
            dismissButton = {
                TextButton(onClick = { dismissedUpdateVersion = state.versionName }) { Text("Later") }
            },
        )
    }

    if (meteredPromptVisible && state.versionName != null) {
        AlertDialog(
            onDismissRequest = { dismissedMeteredVersion = state.versionName },
            title = { Text("Download using metered data?") },
            text = {
                Text("Version ${state.versionName} is ${formatUpdateSize(state.size ?: 0L)}. Downloading may use mobile data or other metered data.")
            },
            confirmButton = {
                TextButton(onClick = {
                    dismissedMeteredVersion = state.versionName
                    onDownloadMetered()
                }) { Text("Download") }
            },
            dismissButton = {
                TextButton(onClick = { dismissedMeteredVersion = state.versionName }) { Text("Later") }
            },
        )
    }
}

@Composable
private fun UpdateStatusText(state: UpdateUiState, canInstall: Boolean) {
    when (state.status) {
        UpdateStatus.IDLE -> Text("Check the latest stable GitHub release.", style = MaterialTheme.typography.bodyMedium)
        UpdateStatus.CHECKING -> Text("Checking GitHub Releases…", style = MaterialTheme.typography.bodyMedium)
        UpdateStatus.DOWNLOADING -> Text("Downloading and verifying the update…", style = MaterialTheme.typography.bodyMedium)
        UpdateStatus.AVAILABLE -> {
            Text("Version ${state.versionName} is available · ${formatUpdateSize(state.size ?: 0L)}", style = MaterialTheme.typography.bodyMedium)
            Text(state.message ?: "The APK will download automatically on an unmetered network when sharing is idle.", style = MaterialTheme.typography.bodySmall)
            if (!canInstall) Text("Sharing stays available while the update waits.", style = MaterialTheme.typography.bodySmall)
            if (state.releaseNotes.isNotBlank()) Text(state.releaseNotes, style = MaterialTheme.typography.bodySmall)
        }
        UpdateStatus.METERED_CONSENT -> {
            Text("Version ${state.versionName} is available · ${formatUpdateSize(state.size ?: 0L)}", style = MaterialTheme.typography.bodyMedium)
            Text("Confirm before downloading on a metered network.", style = MaterialTheme.typography.bodySmall)
        }
        UpdateStatus.READY -> {
            Text("Version ${state.versionName} is ready · ${formatUpdateSize(state.size ?: 0L)}", style = MaterialTheme.typography.bodyMedium)
            if (state.message != null) Text(state.message, style = MaterialTheme.typography.bodySmall)
            if (state.releaseNotes.isNotBlank()) Text(state.releaseNotes, style = MaterialTheme.typography.bodySmall)
        }
        UpdateStatus.UP_TO_DATE -> Text(state.message ?: "HopBridge is up to date.", style = MaterialTheme.typography.bodyMedium)
        UpdateStatus.FAILED -> Text(state.message ?: "The update check failed. Sharing remains available.", style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun UpdateDetails(state: UpdateUiState) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Version ${state.versionName} · ${formatUpdateSize(state.size ?: 0L)}")
        Text(if (state.releaseNotes.isBlank()) "No release notes were provided." else state.releaseNotes)
        Text("Android will ask you to confirm the installation.", style = MaterialTheme.typography.bodySmall)
    }
}

private fun formatUpdateSize(bytes: Long): String = when {
    bytes < 1_000_000L -> "${bytes / 1_000L} KB"
    else -> String.format(Locale.ROOT, "%.1f MB", bytes / 1_000_000.0)
}
