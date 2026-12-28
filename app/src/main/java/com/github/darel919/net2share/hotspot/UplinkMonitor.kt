package com.github.darel919.net2share.hotspot

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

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
}

internal class DefaultUplinkMonitor(
    private val connectivityManager: ConnectivityManager,
    private val selectedNetwork: Network,
    private val allowMetered: Boolean,
    private val onChange: (String) -> Unit,
) : AutoCloseable {
    @Volatile private var closed = false
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (!closed && network != selectedNetwork) onChange("The active upstream network changed.")
        }

        override fun onLost(network: Network) {
            if (!closed && network == selectedNetwork) onChange("The active upstream network was lost.")
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            if (closed || network != selectedNetwork) return
            if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            ) {
                onChange("Upstream internet validation was lost.")
            } else if (!allowMetered &&
                (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                    !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
            ) {
                onChange("The upstream became metered or its cost became unknown and needs your approval.")
            }
        }
    }

    fun start() {
        connectivityManager.registerDefaultNetworkCallback(callback)
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { connectivityManager.unregisterNetworkCallback(callback) }
    }
}
