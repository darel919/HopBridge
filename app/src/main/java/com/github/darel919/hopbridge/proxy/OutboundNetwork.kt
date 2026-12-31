package com.github.darel919.hopbridge.proxy

import java.net.InetAddress
import java.net.Socket

internal fun interface HostAddressResolver {
    fun resolve(host: String): List<InetAddress>
}

internal fun interface NumericAddressDialer {
    fun connect(
        address: InetAddress,
        port: Int,
        timeoutMillis: Int,
        onSocketCreated: (Socket) -> Boolean,
    ): Socket
}

internal interface OutboundNetwork : HostAddressResolver, NumericAddressDialer
