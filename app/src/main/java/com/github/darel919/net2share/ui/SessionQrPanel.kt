package com.github.darel919.net2share.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.github.darel919.net2share.hotspot.HotspotSnapshot
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

@Composable
internal fun SessionQrSection(snapshot: HotspotSnapshot.Active, setupUrl: String?) {
    var selectedQr by remember(snapshot.sessionId) { mutableStateOf(SetupQr.Wifi) }
    val wifiQr = remember(snapshot.sessionId, snapshot.ssid, snapshot.passphrase) {
        createQrBitmap(wifiQrPayload(snapshot.ssid, snapshot.passphrase))
    }
    val setupQr = remember(setupUrl) { setupUrl?.let(::createQrBitmap) }
    val pacUrl = snapshot.setup.pacUrl
    val pacQr = remember(pacUrl) { pacUrl?.let(::createQrBitmap) }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= 400.dp) {
            Column(Modifier.fillMaxWidth()) {
                TabletQrPanels(snapshot, setupUrl, selectedQr, wifiQr, setupQr, pacQr)
                if (pacUrl != null) {
                    TextButton(onClick = { selectedQr = SetupQr.Pac }) {
                        Text("Show PAC URL")
                    }
                }
            }
        } else {
            CompactQrPanels(selectedQr, { selectedQr = it }, setupUrl, pacUrl, wifiQr, setupQr, pacQr)
        }
    }
}

@Composable
private fun TabletQrPanels(
    snapshot: HotspotSnapshot.Active,
    setupUrl: String?,
    selectedQr: SetupQr,
    wifiQr: Bitmap?,
    setupQr: Bitmap?,
    pacQr: Bitmap?,
) {
    val instructionsOpened = snapshot.setup.observations.takeIf {
        it.generation == snapshot.setup.generation
    }?.instructionsOpenedCount ?: 0L
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            QrPane("1 · Join Wi-Fi", "Protected Wi-Fi QR code", wifiQr, "Scan to join the protected network.", instructionsOpened == 0L, Modifier.weight(1f))
            QrPane(
                "2 · Set up internet",
                "QR code for the local offline setup page",
                setupQr,
                setupUrl ?: "The setup page is unavailable.",
                instructionsOpened > 0L,
                Modifier.weight(1f),
            )
        }
        if (selectedQr == SetupQr.Pac && pacQr != null) {
            QrPane("Show PAC URL", "QR code for the proxy auto-configuration URL", pacQr, "Copy this address into proxy settings.", true, Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun CompactQrPanels(
    selectedQr: SetupQr,
    onSelect: (SetupQr) -> Unit,
    setupUrl: String?,
    pacUrl: String?,
    wifiQr: Bitmap?,
    setupQr: Bitmap?,
    pacQr: Bitmap?,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        SetupQr.entries.filter { it != SetupQr.Pac || pacUrl != null }.forEach { choice ->
            QrChoiceButton(choice, selectedQr == choice, Modifier.weight(1f), { onSelect(choice) })
        }
    }
    val visibleQr = if (selectedQr == SetupQr.Pac && pacUrl == null) SetupQr.Wifi else selectedQr
    val content = qrContent(visibleQr, wifiQr, setupQr, pacQr, setupUrl)
    QrPane(content.title, content.description, content.bitmap, content.detail, true, Modifier.fillMaxWidth())
}

@Composable
private fun QrChoiceButton(choice: SetupQr, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val accessibleModifier = modifier.semantics { contentDescription = choice.label }
    if (selected) {
        Button(onClick = onClick, modifier = accessibleModifier) { Text(choice.shortLabel) }
    } else {
        OutlinedButton(onClick = onClick, modifier = accessibleModifier) { Text(choice.shortLabel) }
    }
}

@Composable
private fun QrPane(
    title: String,
    contentDescription: String,
    bitmap: Bitmap?,
    detail: String,
    highlighted: Boolean,
    modifier: Modifier,
) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(
            containerColor = if (highlighted) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(10.dp)) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                if (bitmap == null) {
                    Text("QR code unavailable. Use the values below.", color = MaterialTheme.colorScheme.error)
                } else {
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = contentDescription,
                        modifier = Modifier.padding(top = 8.dp).size(minOf(this@BoxWithConstraints.maxWidth, 176.dp)).clip(RoundedCornerShape(10.dp)),
                    )
                }
                Text(detail, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
            }
        }
    }
}

private data class QrContent(
    val title: String,
    val bitmap: Bitmap?,
    val description: String,
    val detail: String,
)

private fun qrContent(visibleQr: SetupQr, wifiQr: Bitmap?, setupQr: Bitmap?, pacQr: Bitmap?, setupUrl: String?): QrContent = when (visibleQr) {
    SetupQr.Wifi -> QrContent("1 · Join Wi-Fi", wifiQr, "Protected Wi-Fi QR code", "Scan to join the protected network.")
    SetupQr.Setup -> QrContent("2 · Set up internet", setupQr, "QR code for the local offline setup page", setupUrl ?: "The setup page is unavailable.")
    SetupQr.Pac -> QrContent("Show PAC URL", pacQr, "QR code for the proxy auto-configuration URL", "Copy this address into proxy settings.")
}

private fun wifiQrPayload(ssid: String, password: String): String =
    "WIFI:T:WPA;S:${escapeQr(ssid)};P:${escapeQr(password)};;"

private fun escapeQr(value: String): String = buildString {
    value.forEach { character ->
        if (character in "\\;,:\"") append('\\')
        append(character)
    }
}

private fun createQrBitmap(content: String): Bitmap? = runCatching {
    val matrix = QRCodeWriter().encode(
        content,
        BarcodeFormat.QR_CODE,
        QR_SIZE,
        QR_SIZE,
        mapOf(EncodeHintType.MARGIN to 4, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M),
    )
    Bitmap.createBitmap(QR_SIZE, QR_SIZE, Bitmap.Config.ARGB_8888).apply {
        for (x in 0 until QR_SIZE) {
            for (y in 0 until QR_SIZE) setPixel(x, y, if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
        }
    }
}.getOrNull()

private enum class SetupQr(val label: String, val shortLabel: String) {
    Wifi("1 · Join Wi-Fi QR", "Wi-Fi"),
    Setup("2 · Local setup QR", "Setup"),
    Pac("Show PAC URL QR", "PAC"),
}

private const val QR_SIZE = 512
