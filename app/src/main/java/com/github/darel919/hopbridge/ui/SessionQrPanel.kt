package com.github.darel919.hopbridge.ui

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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.github.darel919.hopbridge.hotspot.HotspotSnapshot
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

@Composable
internal fun SessionQrSection(snapshot: HotspotSnapshot.Active, setupUrl: String?) {
    val pacUrl = snapshot.setup.pacUrl
    var selectedQr by remember(snapshot.sessionId, pacUrl, setupUrl) {
        mutableStateOf(when {
            pacUrl != null -> SetupQr.Pac
            setupUrl != null -> SetupQr.Setup
            else -> SetupQr.Wifi
        })
    }
    val wifiQr = remember(snapshot.sessionId, snapshot.ssid, snapshot.passphrase) {
        createQrBitmap(wifiQrPayload(snapshot.ssid, snapshot.passphrase))
    }
    val setupQr = remember(setupUrl) { setupUrl?.let(::createQrBitmap) }
    val pacQr = remember(pacUrl) { pacUrl?.let(::createQrBitmap) }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val available = SetupQr.entries.filter { choice ->
            when (choice) {
                SetupQr.Pac -> pacUrl != null
                SetupQr.Setup -> setupUrl != null
                SetupQr.Wifi -> true
            }
        }
        if (maxWidth >= 680.dp && LocalDensity.current.fontScale < 1.3f) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                available.forEach { choice ->
                    val qr = when (choice) {
                        SetupQr.Pac -> pacQr
                        SetupQr.Setup -> setupQr
                        SetupQr.Wifi -> wifiQr
                    }
                    QrPane(
                        title = choice.title,
                        qrDescription = choice.accessibilityDescription,
                        bitmap = qr,
                        detail = choice.detail(pacUrl, setupUrl),
                        highlighted = choice == SetupQr.Pac || (pacUrl == null && choice == SetupQr.Setup),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    available.forEach { choice ->
                        QrChoiceButton(choice, selectedQr == choice, Modifier.weight(1f)) { selectedQr = choice }
                    }
                }
                val choice = selectedQr.takeIf(available::contains) ?: available.first()
                val qr = when (choice) {
                    SetupQr.Pac -> pacQr
                    SetupQr.Setup -> setupQr
                    SetupQr.Wifi -> wifiQr
                }
                QrPane(
                    title = choice.title,
                    qrDescription = choice.accessibilityDescription,
                    bitmap = qr,
                    detail = choice.detail(pacUrl, setupUrl),
                    highlighted = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun QrChoiceButton(choice: SetupQr, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val accessibleModifier = modifier.semantics { contentDescription = choice.accessibilityDescription }
    if (selected) {
        Button(onClick = onClick, modifier = accessibleModifier) { Text(choice.shortLabel) }
    } else {
        OutlinedButton(onClick = onClick, modifier = accessibleModifier) { Text(choice.shortLabel) }
    }
}

@Composable
private fun QrPane(
    title: String,
    qrDescription: String,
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
        BoxWithConstraints(Modifier.fillMaxWidth().padding(12.dp)) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                if (bitmap == null) {
                    Text("QR code unavailable. Use the values below.", color = MaterialTheme.colorScheme.error)
                } else {
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = qrDescription,
                        modifier = Modifier.padding(top = 10.dp).size(minOf(this@BoxWithConstraints.maxWidth, 220.dp)).clip(RoundedCornerShape(10.dp)),
                    )
                }
                Text(detail, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 10.dp))
            }
        }
    }
}

private enum class SetupQr(
    val shortLabel: String,
    val title: String,
    val accessibilityDescription: String,
) {
    Pac("PAC", "PAC · Automatic setup", "QR code for the PAC automatic setup address"),
    Setup("Setup", "Offline setup guide", "QR code for the local offline setup page"),
    Wifi("Wi-Fi", "Join this Wi-Fi", "Protected Wi-Fi QR code");

    fun detail(pacUrl: String?, setupUrl: String?): String = when (this) {
        Pac -> pacUrl ?: "PAC setup is unavailable. Use the manual proxy values below."
        Setup -> setupUrl ?: "The offline setup guide is unavailable. Use the manual proxy values below."
        Wifi -> "Scan to join the protected guest network."
    }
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

private const val QR_SIZE = 512
