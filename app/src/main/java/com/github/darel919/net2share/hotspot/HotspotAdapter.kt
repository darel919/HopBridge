package com.github.darel919.net2share.hotspot

import android.net.Network

internal class HotspotAdapter(
    private val localHotspot: LocalOnlyHotspotAdapter,
    private val wifiDirectGroupOwner: WifiDirectGroupOwnerAdapter,
) {
    fun supportsWifiDirectGroupOwner(): Boolean = wifiDirectGroupOwner.isAvailable()

    fun start(
        accessMode: HotspotAccessMode,
        credentials: HotspotCredentials?,
        requiredWifiNetworks: Set<Network>,
        onEvent: (LocalHotspotEvent) -> Unit,
    ): Boolean = when (accessMode) {
        HotspotAccessMode.LocalHotspot -> localHotspot.start(credentials, onEvent)
        HotspotAccessMode.WifiDirectGroupOwner -> if (credentials == null) {
            wifiDirectGroupOwner.start(requiredWifiNetworks, onEvent)
        } else {
            onEvent(LocalHotspotEvent.Failed(
                "Wi-Fi Direct uses a separate guest Wi-Fi name and password. Clear the custom Wi-Fi name and password before starting this fallback.",
            ))
            true
        }
    }

    fun stop(): String? {
        val failures = listOfNotNull(wifiDirectGroupOwner.stop(), localHotspot.stop())
        return failures.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    fun hasOwnedResources(): Boolean = localHotspot.hasOwnedResources() || wifiDirectGroupOwner.hasOwnedResources()
}
