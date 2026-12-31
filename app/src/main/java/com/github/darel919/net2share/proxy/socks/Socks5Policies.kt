package com.github.darel919.net2share.proxy.socks

import java.net.InetAddress

internal enum class Socks5TrafficDirection {
    TO_INTERNET,
    FROM_INTERNET,
}

internal interface Socks5ByteBudget {
    fun reserve(
        peerAddress: InetAddress,
        destination: Socks5Endpoint,
        direction: Socks5TrafficDirection,
        payloadBytes: Int,
    ): Socks5ByteReservation?
}

internal interface Socks5ByteReservation : AutoCloseable {
    fun commit()
}

internal fun interface Socks5GuestApproval {
    fun acquire(peerAddress: InetAddress, generation: Long): Socks5GuestLease?
}

internal interface Socks5GuestLease : AutoCloseable {
    fun isValid(): Boolean
}

internal fun interface Socks5TcpDestinationPolicy {
    fun allows(destination: Socks5Endpoint, address: InetAddress): Boolean
}

internal object PublicSocks5TcpDestinationPolicy : Socks5TcpDestinationPolicy {
    override fun allows(destination: Socks5Endpoint, address: InetAddress): Boolean = destination.port in 1..65535
}
