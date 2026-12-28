package com.github.darel919.net2share.hotspot

import android.net.ConnectivityManager
import android.net.Network
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

internal data class InterfaceSnapshot(
    val interfaces: Map<String, Set<String>>,
    val networkAddresses: Set<String>,
)

internal data class HotspotInterfaceBinding(
    val address: Inet4Address,
    val prefixLength: Short,
    val interfaceIndex: Int,
) {
    val hostAddress: String
        get() = address.hostAddress ?: ""

    fun containsPeer(peer: InetAddress): Boolean {
        val peerBytes = peer.address
        if (peerBytes.size != 4) return false
        val ownBytes = address.address
        val mask = if (prefixLength == 0.toShort()) 0 else (0xffffffffL shl (32 - prefixLength)) and 0xffffffffL
        val ownValue = ownBytes.fold(0L) { value, byte -> (value shl 8) or (byte.toLong() and 255) }
        val peerValue = peerBytes.fold(0L) { value, byte -> (value shl 8) or (byte.toLong() and 255) }
        return (ownValue and mask) == (peerValue and mask)
    }

    fun stillOwned(): Boolean {
        return runCatching {
            val networkInterface = NetworkInterface.getByInetAddress(address) ?: return@runCatching false
            networkInterface.isUp && networkInterface.index == interfaceIndex &&
                networkInterface.interfaceAddresses.any {
                    it.address.address.contentEquals(address.address) && it.networkPrefixLength == prefixLength
                }
        }.getOrDefault(false)
    }
}

internal sealed interface InterfaceResolution {
    data class Resolved(val binding: HotspotInterfaceBinding, val localAddresses: Set<InetAddress>) : InterfaceResolution
    data object Ambiguous : InterfaceResolution
}

internal object HotspotInterfaceResolver {
    fun capture(connectivityManager: ConnectivityManager): InterfaceSnapshot {
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull()
            ?: return InterfaceSnapshot(
                emptyMap(),
                connectivityAddresses(connectivityManager).mapTo(linkedSetOf()) { it.hostAddress },
            )
        val state = linkedMapOf<String, Set<String>>()
        while (interfaces.hasMoreElements()) {
            val networkInterface = interfaces.nextElement()
            val name = runCatching { networkInterface.name }.getOrNull() ?: continue
            val addresses = runCatching { networkInterface.interfaceAddresses }.getOrDefault(emptyList())
            state[name] = addresses.mapTo(linkedSetOf()) {
                "${it.address.hostAddress}/${it.networkPrefixLength}"
            }
        }
        val networkAddresses = connectivityAddresses(connectivityManager).mapTo(linkedSetOf()) { it.hostAddress }
        return InterfaceSnapshot(state, networkAddresses)
    }

    fun resolve(before: InterfaceSnapshot): InterfaceResolution {
        val after = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull()
            ?: return InterfaceResolution.Ambiguous
        val localAddresses = linkedSetOf<InetAddress>()
        val candidates = mutableListOf<HotspotInterfaceBinding>()
        while (after.hasMoreElements()) {
            val networkInterface = after.nextElement()
            val addresses = runCatching { networkInterface.interfaceAddresses }.getOrDefault(emptyList())
            addresses.forEach { localAddresses += it.address }
            val isUsable = runCatching {
                networkInterface.isUp && !networkInterface.isLoopback && !networkInterface.isPointToPoint &&
                    !networkInterface.isVirtual && !excludedName(networkInterface.name)
            }.getOrDefault(false)
            if (!isUsable) continue
            addresses.forEach { interfaceAddress ->
                val address = interfaceAddress.address
                if (address !is Inet4Address || !isPrivateIpv4(address) ||
                    interfaceAddress.networkPrefixLength.toInt() !in 8..30 ||
                    before.networkAddresses.contains(address.hostAddress)
                ) return@forEach
                val signature = "${address.hostAddress}/${interfaceAddress.networkPrefixLength}"
                if (before.interfaces[networkInterface.name]?.contains(signature) == true) return@forEach
                candidates += HotspotInterfaceBinding(address, interfaceAddress.networkPrefixLength, networkInterface.index)
            }
        }
        val distinctCandidates = candidates.distinctBy { "${it.interfaceIndex}:${it.hostAddress}" }
        return if (distinctCandidates.size == 1) {
            InterfaceResolution.Resolved(distinctCandidates.single(), localAddresses)
        } else {
            InterfaceResolution.Ambiguous
        }
    }

    private fun connectivityAddresses(connectivityManager: ConnectivityManager): Set<InetAddress> {
        val result = linkedSetOf<InetAddress>()
        val networks: Array<Network> = runCatching { connectivityManager.allNetworks }.getOrDefault(emptyArray())
        networks.forEach { network ->
            runCatching { connectivityManager.getLinkProperties(network)?.linkAddresses }.getOrNull()
                ?.forEach { result += it.address }
        }
        return result
    }

    private fun isPrivateIpv4(address: Inet4Address): Boolean {
        val bytes = address.address.map { it.toInt() and 255 }
        return bytes[0] == 10 ||
            bytes[0] == 172 && bytes[1] in 16..31 ||
            bytes[0] == 192 && bytes[1] == 168
    }

    private fun excludedName(name: String): Boolean {
        val normalized = name.lowercase()
        return listOf("tun", "tailscale", "wireguard", "wg", "rmnet", "ccmni", "wwan", "p2p", "usb", "bluetooth", "dummy", "clat", "lo").any(normalized::startsWith)
    }
}
