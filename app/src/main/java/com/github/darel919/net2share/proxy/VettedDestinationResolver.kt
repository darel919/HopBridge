package com.github.darel919.net2share.proxy

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.ThreadPoolExecutor

internal sealed interface DestinationResolution {
    data class Allowed(val addresses: List<InetAddress>) : DestinationResolution
    data object Blocked : DestinationResolution
    data object TimedOut : DestinationResolution
    data object Failed : DestinationResolution
}

internal class VettedDestinationResolver(
    private val resolver: HostAddressResolver,
    private val dnsPool: ThreadPoolExecutor,
    private val localAddresses: Set<InetAddress>,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    private val maxAddresses: Int = MAX_ADDRESSES,
) {
    private val lookups = DnsLookupCoordinator.forGeneration(dnsPool)

    fun resolve(host: String): DestinationResolution = when (
        val lookup = lookups.resolve(host, resolver, dnsPool, timeoutMillis)
    ) {
        is DnsLookupResult.Resolved -> vet(lookup.addresses)
        DnsLookupResult.TimedOut -> DestinationResolution.TimedOut
        DnsLookupResult.Failed -> DestinationResolution.Failed
    }

    private fun vet(addresses: List<InetAddress>): DestinationResolution {
        if (addresses.isEmpty() || addresses.size > maxAddresses ||
            addresses.any { !DestinationAddressPolicy.accepts(it, localAddresses) }
        ) {
            return DestinationResolution.Blocked
        }
        return DestinationResolution.Allowed(
            interleaveFamilies(addresses.distinctBy { it.address.toList() })
        )
    }

    private fun interleaveFamilies(addresses: List<InetAddress>): List<InetAddress> {
        val ipv4: List<InetAddress> = addresses.filterIsInstance<Inet4Address>()
        val ipv6: List<InetAddress> = addresses.filterIsInstance<Inet6Address>()
        if (ipv4.isEmpty() || ipv6.isEmpty()) return addresses
        val (first, second) = if (addresses.first() is Inet4Address) ipv4 to ipv6 else ipv6 to ipv4
        val result = ArrayList<InetAddress>(addresses.size)
        var firstIndex = 0
        var secondIndex = 0
        while (firstIndex < first.size || secondIndex < second.size) {
            if (firstIndex < first.size) result += first[firstIndex++]
            if (secondIndex < second.size) result += second[secondIndex++]
        }
        return result
    }

    private companion object {
        const val DEFAULT_TIMEOUT_MILLIS = 10_000L
        const val MAX_ADDRESSES = 16
    }
}
