package com.github.darel919.net2share.proxy

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

internal object DestinationAddressPolicy {
    fun accepts(address: InetAddress, localAddresses: Set<InetAddress>): Boolean {
        if (localAddresses.any { it.address.contentEquals(address.address) }) return false
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) return false
        return when (address) {
            is Inet4Address -> acceptsIpv4(address.address)
            is Inet6Address -> acceptsIpv6Destination(address.address, localAddresses)
            else -> false
        }
    }

    private fun acceptsIpv6Destination(bytes: ByteArray, localAddresses: Set<InetAddress>): Boolean {
        val mappedIpv4 = mappedIpv4Bytes(bytes)
        if (mappedIpv4 != null && localAddresses.any { it.address.contentEquals(mappedIpv4) }) return false
        return acceptsIpv6(bytes)
    }

    private fun acceptsIpv4(bytes: ByteArray): Boolean {
        val first = bytes[0].toInt() and 255
        val second = bytes[1].toInt() and 255
        val third = bytes[2].toInt() and 255
        return when {
            first == 0 || first == 10 || first == 127 || first >= 224 -> false
            first == 100 && second in 64..127 -> false
            first == 169 && second == 254 -> false
            first == 172 && second in 16..31 -> false
            first == 192 && second == 168 -> false
            first == 192 && second == 0 && third == 0 -> false
            first == 192 && second == 0 && third == 2 -> false
            first == 192 && second == 88 && third == 99 -> false
            first == 198 && second in 18..19 -> false
            first == 198 && second == 51 && third == 100 -> false
            first == 203 && second == 0 && third == 113 -> false
            else -> true
        }
    }

    private fun acceptsIpv6(bytes: ByteArray): Boolean {
        if (bytes.size != 16) return false
        if (bytes.all { it == 0.toByte() }) return false
        if (bytes.take(15).all { it == 0.toByte() } && bytes[15] == 1.toByte()) return false
        val first = bytes[0].toInt() and 255
        val second = bytes[1].toInt() and 255
        mappedIpv4Bytes(bytes)?.let { return acceptsIpv4(it) }
        if (bytes.take(12).all { it == 0.toByte() }) return false
        if (first !in 0x20..0x3f) return false
        if (first == 0x20 && second == 0x01 && (bytes[2].toInt() and 255) <= 1) return false
        if (first == 0x20 && second == 0x01 && (bytes[2].toInt() and 255) == 0x0d &&
            (bytes[3].toInt() and 255) == 0xb8
        ) return false
        if (first == 0x20 && second == 0x02) return false
        if (first == 0x3f && second == 0xff) return false
        return true
    }

    private fun mappedIpv4Bytes(bytes: ByteArray): ByteArray? =
        if (bytes.size == 16 && bytes.take(10).all { it == 0.toByte() } &&
            bytes[10] == 0xff.toByte() && bytes[11] == 0xff.toByte()
        ) {
            bytes.copyOfRange(12, 16)
        } else {
            null
        }
}

internal interface OutboundNetwork {
    fun resolve(host: String): List<InetAddress>
    fun connect(address: InetAddress, port: Int, timeoutMillis: Int, onSocketCreated: (java.net.Socket) -> Boolean): java.net.Socket
}
