package com.github.darel919.net2share.hotspot

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.util.concurrent.atomic.AtomicBoolean

internal data class UplinkSelection(
    val network: Network,
    val label: String,
    val metered: Boolean,
    val costUnknown: Boolean,
)

internal sealed interface UplinkCheck {
    data class Ready(val selection: UplinkSelection) : UplinkCheck
    data class Blocked(val message: String) : UplinkCheck
}

internal data class UplinkChange(
    val message: String,
    val wifiAssociationLost: Boolean = false,
)

internal object UplinkSelector {
    fun current(connectivityManager: ConnectivityManager): UplinkCheck {
        val network = connectivityManager.activeNetwork ?: return UplinkCheck.Blocked("No active upstream network is available.")
        val capabilities = connectivityManager.getNetworkCapabilities(network)
            ?: return UplinkCheck.Blocked("Android could not confirm the active upstream network.")
        if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
            !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        ) {
            return UplinkCheck.Blocked("The active upstream does not currently have validated internet access.")
        }
        val label = when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN route · underlying source unknown"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile data"
            else -> "Unknown network"
        }
        return UplinkCheck.Ready(
            UplinkSelection(
                network = network,
                label = label,
                metered = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                costUnknown = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
            ),
        )
    }

    fun wifiNetworks(connectivityManager: ConnectivityManager): Set<Network> =
        connectivityManager.allNetworks.filterTo(linkedSetOf()) { network ->
            connectivityManager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
}

internal class DefaultUplinkMonitor(
    private val connectivityManager: ConnectivityManager,
    private val selectedNetwork: Network,
    private val requiredWifiNetworks: Set<Network>,
    private val allowMetered: Boolean,
    private val onChange: (UplinkChange) -> Unit,
) : AutoCloseable {
    @Volatile private var closed = false
    private val changeReported = AtomicBoolean(false)
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (network != selectedNetwork) {
                val wifiLost = requiredWifiNetworks.isNotEmpty() && !wifiAssociationPresent()
                reportChange(
                    if (wifiLost) {
                        "The Wi-Fi connection used by this upstream was lost. The hotspot will be released."
                    } else {
                        "The active upstream network changed."
                    },
                    wifiLost,
                )
            }
        }

        override fun onLost(network: Network) {
            if (network == selectedNetwork) {
                val wifiLost = network in requiredWifiNetworks ||
                    requiredWifiNetworks.isNotEmpty() && !wifiAssociationPresent()
                reportChange(
                    if (wifiLost) {
                        "The Wi-Fi connection used by this upstream was lost. The hotspot will be released."
                    } else {
                        "The active upstream network was lost."
                    },
                    wifiLost,
                )
            }
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            if (network != selectedNetwork) return
            if (requiredWifiNetworks.isNotEmpty() && !wifiAssociationPresent()) {
                reportChange("The Wi-Fi connection used by this upstream was lost. The hotspot will be released.", true)
                return
            }
            if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            ) {
                reportChange("Upstream internet validation was lost.")
            } else if (!allowMetered &&
                (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                    !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
            ) {
                reportChange("The upstream became metered or its cost became unknown and needs your approval.")
            }
        }
    }
    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) {
            if (network in requiredWifiNetworks) {
                reportChange("The Wi-Fi connection used by this upstream was lost. The hotspot will be released.", true)
            }
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            if (network in requiredWifiNetworks && !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                reportChange("The Wi-Fi connection used by this upstream changed. The hotspot will be released.", true)
            }
        }
    }

    fun start() {
        connectivityManager.registerDefaultNetworkCallback(callback)
        try {
            if (requiredWifiNetworks.isNotEmpty()) {
                connectivityManager.registerNetworkCallback(
                    NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
                    wifiCallback,
                )
                if (!UplinkSelector.wifiNetworks(connectivityManager).containsAll(requiredWifiNetworks)) {
                    throw IllegalStateException("The Wi-Fi connection used by this upstream was lost while sharing started.")
                }
            }
        } catch (failure: RuntimeException) {
            close()
            throw failure
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { connectivityManager.unregisterNetworkCallback(callback) }
        if (requiredWifiNetworks.isNotEmpty()) {
            runCatching { connectivityManager.unregisterNetworkCallback(wifiCallback) }
        }
    }

    private fun reportChange(message: String, wifiAssociationLost: Boolean = false) {
        if (!closed && changeReported.compareAndSet(false, true)) onChange(UplinkChange(message, wifiAssociationLost))
    }

    private fun wifiAssociationPresent(): Boolean =
        UplinkSelector.wifiNetworks(connectivityManager).containsAll(requiredWifiNetworks)
}
