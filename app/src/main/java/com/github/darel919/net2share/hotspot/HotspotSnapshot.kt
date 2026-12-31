package com.github.darel919.net2share.hotspot

import com.github.darel919.net2share.proxy.ProxyDiagnosticSnapshot
import com.github.darel919.net2share.setup.SetupServiceStatus

internal sealed interface HotspotSnapshot {
    val hasStoppableSession: Boolean
        get() = this == Starting || this is Active || this is Paused || (this is Failed && cleanupRequired)

    data object Idle : HotspotSnapshot

    data object Starting : HotspotSnapshot

    data class Active(
        val sessionId: Long,
        val ssid: String,
        val passphrase: String,
        val accessMode: HotspotAccessMode = HotspotAccessMode.LocalHotspot,
        val customCredentialsConfirmed: Boolean,
        val proxyHost: String,
        val proxyPort: Int,
        val helpUrl: String,
        val byteLimit: Long?,
        val proxyReady: Boolean,
        val verificationEnabled: Boolean,
        val externalObservation: ExternalSourceObservation?,
        val approvalPending: Boolean,
        val approvalAgeMillis: Long?,
        val peerApproved: Boolean,
        val activeStreams: Int,
        val bytesToInternet: Long,
        val bytesFromInternet: Long,
        val downloadBytesPerSecond: Double,
        val uploadBytesPerSecond: Double,
        val elapsedMillis: Long,
        val uplinkLabel: String,
        val metered: Boolean,
        val upstreamCostUnknown: Boolean,
        val diagnostics: ProxyDiagnosticSnapshot,
        val setup: SetupServiceStatus,
        val usageSessionId: String? = null,
        val socksPort: Int? = null,
        val sharingMode: SharingMode = SharingMode.STANDARD,
        val upstreamPolicy: UpstreamPolicy = UpstreamPolicy.VPN_REQUIRED,
    ) : HotspotSnapshot {
        val hasExchangedBytes: Boolean
            get() = bytesToInternet > 0L || bytesFromInternet > 0L

        override fun toString(): String = "Active(<redacted>)"
    }

    data class Paused(
        val sessionId: Long,
        val ssid: String,
        val passphrase: String,
        val accessMode: HotspotAccessMode = HotspotAccessMode.LocalHotspot,
        val customCredentialsConfirmed: Boolean,
        val proxyHost: String,
        val proxyPort: Int,
        val helpUrl: String,
        val reason: String,
        val uplinkLabel: String,
        val metered: Boolean,
        val upstreamCostUnknown: Boolean,
        val bytesToInternet: Long,
        val bytesFromInternet: Long,
        val byteLimit: Long?,
        val proxyReady: Boolean,
        val verificationEnabled: Boolean,
        val externalObservation: ExternalSourceObservation?,
        val limitReached: Boolean,
        val elapsedMillis: Long,
        val diagnostics: ProxyDiagnosticSnapshot,
        val setup: SetupServiceStatus,
        val usageSessionId: String? = null,
    ) : HotspotSnapshot {
        override fun toString(): String = "Paused(<redacted>)"
    }

    data class Failed(
        val message: String,
        val cleanupRequired: Boolean = false,
    ) : HotspotSnapshot

    data class Finished(
        val bytesToInternet: Long,
        val bytesFromInternet: Long,
        val elapsedMillis: Long,
        val diagnostics: ProxyDiagnosticSnapshot = ProxyDiagnosticSnapshot(emptyMap(), emptyList()),
    ) : HotspotSnapshot
}

internal enum class HotspotAccessMode {
    LocalHotspot,
    WifiDirectGroupOwner,
}

internal data class ExternalSourceObservation(
    val addressFamily: String,
    val observedAtElapsedMillis: Long,
)

internal typealias HotspotSnapshotObserver = (HotspotSnapshot) -> Unit

internal sealed interface LocalHotspotEvent {
    data class Ready(
        val ssid: String,
        val passphrase: String,
        val accessMode: HotspotAccessMode = HotspotAccessMode.LocalHotspot,
        val binding: HotspotInterfaceBinding? = null,
        val localAddresses: Set<java.net.InetAddress> = emptySet(),
    ) : LocalHotspotEvent {
        override fun toString(): String = "Ready(<redacted>)"
    }

    data class Failed(
        val message: String,
        val retryable: Boolean = false,
        val fallbackToWifiDirect: Boolean = false,
    ) : LocalHotspotEvent
}
