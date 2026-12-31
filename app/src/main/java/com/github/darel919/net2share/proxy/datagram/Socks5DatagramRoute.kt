package com.github.darel919.net2share.proxy.datagram

import android.net.Network
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.DatagramChannel

internal interface Socks5DatagramRoute {
    fun resolve(host: String): List<InetAddress>
    fun openConnected(remote: InetSocketAddress): DatagramChannel
}

internal class AndroidSocks5DatagramRoute(
    private val network: Network,
) : Socks5DatagramRoute {
    override fun resolve(host: String): List<InetAddress> = network.getAllByName(host).toList()

    override fun openConnected(remote: InetSocketAddress): DatagramChannel {
        val channel = DatagramChannel.open()
        try {
            channel.configureBlocking(false)
            network.bindSocket(channel.socket())
            channel.connect(remote)
            return channel
        } catch (failure: Exception) {
            runCatching { channel.close() }
            throw failure
        }
    }
}
