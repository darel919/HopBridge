package com.github.darel919.hopbridge.proxy

import android.net.Network
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException

internal class AndroidOutboundNetwork(
    private val network: Network,
) : OutboundNetwork {
    override fun resolve(host: String): List<InetAddress> = network.getAllByName(host).toList()

    override fun connect(
        address: InetAddress,
        port: Int,
        timeoutMillis: Int,
        onSocketCreated: (Socket) -> Boolean,
    ): Socket {
        val socket = network.socketFactory.createSocket()
        if (!onSocketCreated(socket)) {
            socket.close()
            throw SocketException("The proxy session ended before the connection started.")
        }
        try {
            socket.connect(InetSocketAddress(address, port), timeoutMillis)
        } catch (failure: Exception) {
            runCatching { socket.close() }
            throw failure
        }
        return socket
    }
}
