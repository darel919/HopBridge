package com.github.darel919.net2share.hotspot

import android.net.ConnectivityManager
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import java.nio.charset.StandardCharsets

internal sealed interface WifiDirectGroupOwnerDetails {
    data object NotReady : WifiDirectGroupOwnerDetails
    data object InvalidCredentials : WifiDirectGroupOwnerDetails
    data class Ready(
        val ssid: String,
        val passphrase: String,
        val identity: WifiDirectGroupIdentity,
        val binding: HotspotInterfaceBinding,
        val localAddresses: Set<java.net.InetAddress>,
    ) : WifiDirectGroupOwnerDetails {
        override fun toString(): String = "Ready(<redacted>)"
    }
}

internal data class WifiDirectGroupIdentity(
    val networkId: Int,
    val interfaceName: String,
    val networkName: String,
    val passphrase: String,
) {
    override fun toString(): String = "WifiDirectGroupIdentity(<redacted>)"

    companion object {
        fun from(group: WifiP2pGroup): WifiDirectGroupIdentity? {
            val interfaceName = group.`interface`?.takeIf(String::isNotBlank) ?: return null
            val networkName = group.networkName?.takeIf(String::isNotBlank) ?: return null
            val passphrase = group.passphrase?.takeIf(String::isNotBlank) ?: return null
            return WifiDirectGroupIdentity(group.networkId, interfaceName, networkName, passphrase)
        }
    }
}

internal object WifiDirectGroupOwnerDetailsResolver {
    fun resolve(
        connectivityManager: ConnectivityManager,
        group: WifiP2pGroup,
        connectionInfo: WifiP2pInfo?,
    ): WifiDirectGroupOwnerDetails {
        val connectionIsGroupOwner = connectionInfo?.let { it.groupFormed && it.isGroupOwner } == true
        if (!group.isGroupOwner || !connectionIsGroupOwner) {
            return WifiDirectGroupOwnerDetails.NotReady
        }
        val ssid = group.networkName?.takeIf(String::isNotBlank) ?: return WifiDirectGroupOwnerDetails.NotReady
        val passphrase = group.passphrase?.takeIf(String::isNotBlank) ?: return WifiDirectGroupOwnerDetails.NotReady
        if (ssid.toByteArray(StandardCharsets.UTF_8).size !in 1..32 || ssid.any(Character::isISOControl) ||
            passphrase.length !in 8..63 || passphrase.any { it.code !in 0x20..0x7e }
        ) return WifiDirectGroupOwnerDetails.InvalidCredentials
        val interfaceName = group.`interface`?.takeIf(String::isNotBlank) ?: return WifiDirectGroupOwnerDetails.NotReady
        val resolution = HotspotInterfaceResolver.resolveOwnedGroupOwner(
            interfaceName,
            connectionInfo.groupOwnerAddress,
        ) as? InterfaceResolution.Resolved ?: return WifiDirectGroupOwnerDetails.NotReady
        val identity = WifiDirectGroupIdentity.from(group) ?: return WifiDirectGroupOwnerDetails.NotReady
        return WifiDirectGroupOwnerDetails.Ready(
            ssid = ssid,
            passphrase = passphrase,
            identity = identity,
            binding = resolution.binding,
            localAddresses = resolution.localAddresses,
        )
    }
}
