package com.github.darel919.net2share.hotspot

import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiSsid
import android.net.wifi.WifiManager
import android.os.Build
import android.os.ext.SdkExtensions
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executor

internal class LocalOnlyHotspotAdapter(
    private val wifiManager: WifiManager,
    private val callbackExecutor: Executor,
) {
    private var requestGeneration = 0L
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var requesting = false

    fun start(
        credentials: HotspotCredentials?,
        onEvent: (LocalHotspotEvent) -> Unit,
    ): Boolean {
        if (requesting || reservation != null) {
            return false
        }

        val requestId = ++requestGeneration
        requesting = true
        val callback = callbackFor(requestId, credentials, onEvent)
        try {
            if (credentials == null) {
                wifiManager.startLocalOnlyHotspot(callback, null)
            } else {
                val availability = HotspotCustomizationAvailability.current()
                if (!availability.available || Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) {
                    failRequest(requestId, onEvent, availability.explanation)
                    return true
                }
                startCustomHotspot(credentials, callback)
            }
        } catch (failure: SecurityException) {
            failRequest(requestId, onEvent, "Android denied hotspot startup. Check location and nearby-device permissions, then try again.")
        } catch (failure: RuntimeException) {
            failRequest(
                requestId,
                onEvent,
                "Android could not start the hotspot in the current Wi-Fi mode. Check Wi-Fi and native tethering, then retry.",
            )
        }
        return true
    }

    private fun startCustomHotspot(
        credentials: HotspotCredentials,
        callback: WifiManager.LocalOnlyHotspotCallback,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA ||
            SdkExtensions.getExtensionVersion(Build.VERSION_CODES.BAKLAVA) < 1
        ) {
            throw IllegalStateException(HotspotCustomizationAvailability.current().explanation)
        }
        val configuration = SoftApConfiguration.Builder()
            .setWifiSsid(WifiSsid.fromBytes(credentials.ssid.toByteArray(StandardCharsets.UTF_8)))
            .setPassphrase(credentials.passphrase, SoftApConfiguration.SECURITY_TYPE_WPA2_PSK)
            .build()
        wifiManager.startLocalOnlyHotspotWithConfiguration(configuration, callbackExecutor, callback)
    }

    fun stop(): String? {
        requestGeneration += 1
        requesting = false
        return releaseReservation()
    }

    fun hasOwnedResources(): Boolean = requesting || reservation != null

    private fun callbackFor(
        requestId: Long,
        requestedCredentials: HotspotCredentials?,
        onEvent: (LocalHotspotEvent) -> Unit,
    ): WifiManager.LocalOnlyHotspotCallback =
        object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(startedReservation: WifiManager.LocalOnlyHotspotReservation) {
                acceptReservation(requestId, startedReservation, requestedCredentials, onEvent)
            }

            override fun onStopped() {
                if (requestId == requestGeneration) {
                    requesting = false
                    reservation = null
                    onEvent(LocalHotspotEvent.Failed("Android stopped the hotspot. Start again to retry."))
                }
            }

            override fun onFailed(reason: Int) {
                if (requestId == requestGeneration) {
                    requesting = false
                    val retryable = reason == WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL ||
                        reason == WifiManager.LocalOnlyHotspotCallback.ERROR_GENERIC
                    onEvent(LocalHotspotEvent.Failed(failureMessage(reason), retryable))
                }
            }
        }

    private fun acceptReservation(
        requestId: Long,
        startedReservation: WifiManager.LocalOnlyHotspotReservation,
        requestedCredentials: HotspotCredentials?,
        onEvent: (LocalHotspotEvent) -> Unit,
    ) {
        if (requestId != requestGeneration || !requesting) {
            startedReservation.close()
            return
        }

        requesting = false
        reservation = startedReservation
        val configuration = try {
            startedReservation.softApConfiguration
        } catch (failure: RuntimeException) {
            failAndRelease(onEvent, "Android started the hotspot but did not provide readable network settings.")
            return
        }

        val passphrase = configuration.passphrase?.takeIf(String::isNotBlank)
        val ssid = configuration.ssid?.takeIf(String::isNotBlank)
        if (configuration.securityType == SoftApConfiguration.SECURITY_TYPE_OPEN || passphrase == null || ssid == null) {
            failAndRelease(onEvent, "Android did not provide a protected Wi-Fi network.")
            return
        }
        if (requestedCredentials != null &&
            (ssid != requestedCredentials.ssid || passphrase != requestedCredentials.passphrase)
        ) {
            failAndRelease(onEvent, "Android did not apply the requested Wi-Fi name and password. The hotspot was released.")
            return
        }

        onEvent(LocalHotspotEvent.Ready(ssid, passphrase))
    }

    private fun failRequest(
        requestId: Long,
        onEvent: (LocalHotspotEvent) -> Unit,
        message: String,
    ) {
        if (requestId == requestGeneration) {
            requesting = false
            onEvent(LocalHotspotEvent.Failed(message))
        }
    }

    private fun failAndRelease(onEvent: (LocalHotspotEvent) -> Unit, message: String) {
        val releaseFailure = releaseReservation()
        onEvent(LocalHotspotEvent.Failed(releaseFailure ?: message))
    }

    private fun releaseReservation(): String? {
        val ownedReservation = reservation ?: return null
        return try {
            ownedReservation.close()
            reservation = null
            null
        } catch (failure: RuntimeException) {
            "Android could not release the hotspot reservation. Tap Stop to retry the release."
        }
    }

    private fun failureMessage(reason: Int): String = when (reason) {
        WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE ->
            "Wi-Fi is in an incompatible mode. Stop native tethering if it is active, then retry."
        WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL ->
            "Android could not allocate a hotspot channel. Wait briefly and retry."
        WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED ->
            "Device policy blocks local hotspot startup. Check with the device administrator."
        else ->
            "Android could not start a local-only hotspot. Check Wi-Fi availability and retry."
    }
}
