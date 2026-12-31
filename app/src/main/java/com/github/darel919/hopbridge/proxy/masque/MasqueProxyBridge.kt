package com.github.darel919.hopbridge.proxy.masque

import com.github.darel919.hopbridge.proxy.datagram.Socks5DatagramRoute
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal class MasqueProxyBridge(
    private val configuration: MasqueServerConfiguration,
    private val bindAddress: InetAddress,
    localAddresses: Set<InetAddress>,
    private val generation: MasqueGeneration,
    private val resolveHost: (String) -> List<InetAddress>,
    private val datagramRoute: Socks5DatagramRoute,
    private val authorizePeer: (InetAddress) -> MasqueAdmission,
    private val sessionQuota: MasqueSessionQuota,
    private val isProxyCurrent: () -> Boolean,
    private val isProxyTrafficAllowed: () -> Boolean,
    private val reservePayload: (InetAddress, MasqueResolvedTarget, MasqueDirection, Int) -> MasquePayloadReservation?,
    onListenerFailure: () -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val routeListeners = ConcurrentHashMap.newKeySet<() -> Unit>()
    private val trafficListeners = ConcurrentHashMap.newKeySet<() -> Unit>()
    private val localAddressSnapshot = localAddresses.toSet()
    private val route = object : MasqueRoute {
        override val generation: MasqueGeneration = this@MasqueProxyBridge.generation
        override val localAddresses: Set<InetAddress> = localAddressSnapshot

        override fun isCurrent(): Boolean = !closed.get() && isProxyCurrent()

        override fun onInvalidated(action: () -> Unit): AutoCloseable =
            register(routeListeners, action, ::isCurrent)

        override fun resolve(host: String): List<InetAddress> {
            if (!isCurrent()) throw IOException("The MASQUE route is unavailable.")
            val addresses = resolveHost(host)
            if (!isCurrent()) throw IOException("The MASQUE route changed during resolution.")
            return addresses
        }

        override fun openConnectedDatagram(target: MasqueResolvedTarget): MasqueConnectedDatagram {
            if (target.generation != generation || !isCurrent()) {
                throw IOException("The MASQUE route is unavailable.")
            }
            val channel = datagramRoute.openConnected(InetSocketAddress(target.address, target.port))
            try {
                if (!channel.isConnected || !isCurrent()) {
                    throw IOException("The MASQUE datagram route is unavailable.")
                }
                return MasqueChannelConnectedDatagram(target, channel)
            } catch (failure: Throwable) {
                runCatching { channel.close() }
                throw failure
            }
        }
    }
    private val approval = object : MasqueApprovalGate {
        override val generation: MasqueGeneration = this@MasqueProxyBridge.generation

        override fun authorize(peer: InetAddress): MasqueAdmission =
            if (route.isCurrent()) authorizePeer(peer) else MasqueAdmission.Disabled
    }
    private val limits = object : MasqueTrafficLimits {
        override val generation: MasqueGeneration = this@MasqueProxyBridge.generation

        override fun isTrafficAllowed(): Boolean = route.isCurrent() && isProxyTrafficAllowed()

        override fun onTrafficStopped(action: () -> Unit): AutoCloseable =
            register(trafficListeners, action, ::isTrafficAllowed)

        override fun reserve(
            peer: InetAddress,
            target: MasqueResolvedTarget,
            direction: MasqueDirection,
            payloadBytes: Int,
        ): MasquePayloadReservation? =
            if (isTrafficAllowed()) reservePayload(peer, target, direction, payloadBytes) else null
    }
    private val endpoint = MasqueConnectUdpEndpoint(
        generation = generation,
        identity = configuration.identity,
        uriTemplate = configuration.uriTemplate,
        route = route,
        approval = approval,
        limits = limits,
        sessionQuota = sessionQuota,
    )
    private val server = MasqueConnectUdpServer(
        endpoint = endpoint,
        bindAddress = bindAddress,
        port = configuration.authority.port,
        onListenerFailure = onListenerFailure,
    )

    fun start() = server.start()

    fun isReady(): Boolean = !closed.get() && server.isReady() && route.isCurrent()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        notifyStopped(routeListeners)
        notifyStopped(trafficListeners)
        server.close()
    }

    private fun register(
        listeners: MutableSet<() -> Unit>,
        action: () -> Unit,
        isActive: () -> Boolean,
    ): AutoCloseable {
        listeners += action
        if (!isActive() && listeners.remove(action)) runCatching(action)
        return AutoCloseable { listeners -= action }
    }

    private fun notifyStopped(listeners: MutableSet<() -> Unit>) {
        listeners.toList().forEach { action -> runCatching(action) }
        listeners.clear()
    }
}

private class MasqueChannelConnectedDatagram(
    override val target: MasqueResolvedTarget,
    private val channel: DatagramChannel,
) : MasqueConnectedDatagram {
    private val closed = AtomicBoolean(false)
    private val receiveBuffer = ByteBuffer.allocate(MasqueCapsuleCodec.MAX_UDP_PAYLOAD_BYTES)

    init {
        channel.configureBlocking(true)
    }

    override fun send(payload: ByteArray) {
        if (closed.get()) throw IOException("The MASQUE datagram route is closed.")
        if (payload.size > MasqueCapsuleCodec.MAX_UDP_PAYLOAD_BYTES) {
            throw IOException("The UDP payload exceeds the datagram limit.")
        }
        val written = channel.write(ByteBuffer.wrap(payload))
        if (written != payload.size) throw IOException("The datagram was not sent completely.")
    }

    override fun receive(): ByteArray? {
        if (closed.get()) return null
        receiveBuffer.clear()
        val count = channel.read(receiveBuffer)
        if (count < 0) return null
        val payload = ByteArray(count)
        receiveBuffer.flip()
        receiveBuffer.get(payload)
        return payload
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) runCatching { channel.close() }
    }
}
