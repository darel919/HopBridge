package com.github.darel919.net2share.proxy.datagram

import com.github.darel919.net2share.proxy.socks.Socks5Address
import com.github.darel919.net2share.proxy.socks.Socks5Endpoint

internal data class Socks5ApprovedUdpDestination(
    val host: String,
    val port: Int,
) {
    init {
        require(host.isNotBlank())
        require(port in 1..65535)
    }
}

internal fun interface Socks5UdpDestinationPolicy {
    fun allows(destination: Socks5Endpoint): Boolean
}

internal class ConfiguredSocks5UdpDestinationPolicy(
    private val defaultAllowedPorts: Set<Int> = setOf(443),
    approvedDestinations: Set<Socks5ApprovedUdpDestination> = emptySet(),
) : Socks5UdpDestinationPolicy {
    private val approved = approvedDestinations.mapTo(HashSet()) {
        Socks5ApprovedUdpDestination(normalizeHost(it.host), it.port)
    }

    init {
        require(defaultAllowedPorts.all { it in 1..65535 })
    }

    override fun allows(destination: Socks5Endpoint): Boolean {
        if (destination.port in defaultAllowedPorts) return true
        return Socks5ApprovedUdpDestination(normalizeHost(destination.address.host()), destination.port) in approved
    }

    private fun normalizeHost(host: String): String = host.trimEnd('.').lowercase()

    private fun Socks5Address.host(): String = when (this) {
        is Socks5Address.Domain -> value
        is Socks5Address.Ip -> value.hostAddress
    }
}
