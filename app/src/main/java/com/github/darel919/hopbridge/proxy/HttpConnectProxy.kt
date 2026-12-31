package com.github.darel919.hopbridge.proxy

import com.github.darel919.hopbridge.hotspot.HotspotInterfaceBinding
import com.github.darel919.hopbridge.proxy.datagram.ConfiguredSocks5UdpDestinationPolicy
import com.github.darel919.hopbridge.proxy.datagram.Socks5DatagramEngine
import com.github.darel919.hopbridge.proxy.datagram.Socks5DatagramRoute
import com.github.darel919.hopbridge.proxy.socks.Socks5Address
import com.github.darel919.hopbridge.proxy.socks.Socks5ByteBudget
import com.github.darel919.hopbridge.proxy.socks.Socks5ByteReservation
import com.github.darel919.hopbridge.proxy.socks.Socks5Endpoint
import com.github.darel919.hopbridge.proxy.socks.Socks5GuestApproval
import com.github.darel919.hopbridge.proxy.socks.Socks5GuestLease
import com.github.darel919.hopbridge.proxy.socks.Socks5Listener
import com.github.darel919.hopbridge.proxy.socks.Socks5TrafficDirection
import com.github.darel919.hopbridge.proxy.masque.MasqueGeneration
import com.github.darel919.hopbridge.proxy.masque.MasqueProxyBridge
import com.github.darel919.hopbridge.proxy.masque.MasqueProxyApprovalGate
import com.github.darel919.hopbridge.proxy.masque.MasqueProxyByteBudget
import com.github.darel919.hopbridge.proxy.masque.MasqueProxySessionQuota
import com.github.darel919.hopbridge.proxy.masque.MasqueServerConfiguration
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal const val DEFAULT_PROXY_PORT = 8080

internal sealed interface ProxyEvent {
    data object AccessChanged : ProxyEvent
    data object TunnelStarted : ProxyEvent
    data object ListenerFailed : ProxyEvent
    data object HotspotInterfaceLost : ProxyEvent
    data object ByteLimitReached : ProxyEvent
    data object ExternalObservationChanged : ProxyEvent
    data object ExternalAddressChanged : ProxyEvent
    data object ExternalProbeFailed : ProxyEvent
    data class UpstreamChanged(val reason: String, val wifiAssociationLost: Boolean = false) : ProxyEvent
}

internal data class ProxySnapshot(
    val activeStreams: Int,
    val bytesToInternet: Long,
    val bytesFromInternet: Long,
    val byteLimitReached: Boolean,
    val trafficEnabled: Boolean,
    val access: PeerAccessState,
    val diagnostics: ProxyDiagnosticSnapshot,
    val socks5Enabled: Boolean = false,
    val socksPort: Int? = null,
)

internal class HttpConnectProxy(
    private val binding: HotspotInterfaceBinding,
    private val localAddresses: Set<InetAddress>,
    private val outboundNetwork: OutboundNetwork,
    private val requireGuestApproval: Boolean,
    private val diagnostics: ProxyDiagnostics,
    private val onEvent: (ProxyEvent) -> Unit,
    private val preferredPort: Int = DEFAULT_PROXY_PORT,
    private val byteLimit: Long? = null,
    private val requireVerification: Boolean = false,
    plainHttpForwardingEnabled: Boolean = false,
    private val onGuestBytes: (peer: String, destination: String, bytes: Int) -> Unit = { _, _, _ -> },
    private val onFailedRequest: (peer: String, destination: String, reason: String) -> Unit = { _, _, _ -> },
    socks5ForwardingEnabled: Boolean = false,
    private val socksDatagramRoute: Socks5DatagramRoute? = null,
    private val masqueServerConfiguration: MasqueServerConfiguration? = null,
) : AutoCloseable {
    private val access = PeerAccessController(requireGuestApproval)
    private val closed = AtomicBoolean(false)
    private val trafficStopped = AtomicBoolean(false)
    private val activeStreams = AtomicInteger(0)
    private val streamPermits = java.util.concurrent.Semaphore(MAX_STREAMS)
    private val bytesToInternet = AtomicLong(0)
    private val bytesFromInternet = AtomicLong(0)
    private val remainingBytes = AtomicLong(byteLimit ?: Long.MAX_VALUE)
    private val byteLimitReached = AtomicBoolean(false)
    private val trafficEnabled = AtomicBoolean(!requireVerification)
    private val plainHttpForwardingEnabled = AtomicBoolean(plainHttpForwardingEnabled)
    private val socks5ForwardingEnabled = AtomicBoolean(socks5ForwardingEnabled)
    private val socksGeneration = System.nanoTime().coerceAtLeast(1L)
    private val socksLock = Any()
    @Volatile private var socksListener: Socks5Listener? = null
    @Volatile private var socksPort: Int? = null
    private val lastVerificationNanos = AtomicLong(if (requireVerification) System.nanoTime() else 0L)
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val activePlainHttpRelays = ConcurrentHashMap<ProxyFlow, ActiveHttpRelay>()
    private val flowSchedulers = ProxyFlowSchedulers(MAX_STREAMS)
    private val handlerPool = ThreadPoolExecutor(
        12,
        12,
        0,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(128),
        namedThreadFactory("hopbridge-proxy-handler"),
        ThreadPoolExecutor.AbortPolicy(),
    )
    private val relayPool = ThreadPoolExecutor(
        0,
        MAX_STREAMS * 2,
        60,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        namedThreadFactory("hopbridge-proxy-relay"),
        ThreadPoolExecutor.AbortPolicy(),
    )
    private val dnsPool = ThreadPoolExecutor(
        8,
        8,
        0,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(64),
        namedThreadFactory("hopbridge-proxy-dns"),
        ThreadPoolExecutor.AbortPolicy(),
    )
    private val monitor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
        namedThreadFactory("hopbridge-proxy-monitor"),
    )
    @Volatile private var listener: ServerSocket? = null
    @Volatile private var masqueBridge: MasqueProxyBridge? = null

    fun start(): Int {
        check(!closed.get())
        val boundListener = bindListener()
        listener = boundListener
        try {
            startMasqueBridge()
        } catch (failure: Exception) {
            close()
            throw failure
        }
        val boundPort = boundListener.localPort
        Thread(::acceptConnections, "hopbridge-proxy-accept").apply {
            isDaemon = true
            start()
        }
        monitor.scheduleWithFixedDelay(::verifyBinding, 5, 5, TimeUnit.SECONDS)
        diagnostics.record("proxy_started")
        if (socks5ForwardingEnabled.get()) startSocks5()
        return boundPort
    }

    fun approvePendingPeer(): Boolean {
        val changed = access.approvePending()
        if (changed) {
            diagnostics.record("guest_approved")
            onEvent(ProxyEvent.AccessChanged)
        }
        return changed
    }

    fun rejectPendingPeer(): Boolean {
        val changed = access.rejectPending()
        if (changed) {
            diagnostics.record("guest_rejected")
            onEvent(ProxyEvent.AccessChanged)
        }
        return changed
    }

    fun setTrafficEnabled(enabled: Boolean) {
        if (enabled && requireVerification) lastVerificationNanos.set(System.nanoTime())
        trafficEnabled.set(enabled)
    }

    fun setPlainHttpForwardingEnabled(enabled: Boolean) {
        plainHttpForwardingEnabled.set(enabled)
        if (!enabled) {
            activePlainHttpRelays.forEach { (flow, relay) -> closePlainHttpRelay(flow, relay) }
        }
    }

    fun setSocks5ForwardingEnabled(enabled: Boolean) {
        socks5ForwardingEnabled.set(enabled)
        if (enabled) startSocks5() else stopSocks5()
    }

    private fun startSocks5() {
        synchronized(socksLock) {
            if (socksListener != null || closed.get() || trafficStopped.get()) return
            val route = socksDatagramRoute
            if (route == null) {
                diagnostics.record("socks_route_unavailable")
                return
            }
            val engine = Socks5DatagramEngine(
                bindAddress = binding.address,
                localAddresses = localAddresses,
                route = route,
                destinationPolicy = ConfiguredSocks5UdpDestinationPolicy(
                    defaultAllowedPorts = SOCKS5_UDP_PORTS,
                ),
                byteBudget = socksByteBudget,
                onByteLimit = ::triggerSocksByteLimit,
                onDrop = { drop -> diagnostics.record(drop.diagnosticCategory) },
            )
            var listener: Socks5Listener? = null
            try {
                listener = Socks5Listener(
                    bindAddress = binding.address,
                    outboundNetwork = outboundNetwork,
                    datagramEngine = engine,
                    guestApproval = socksGuestApproval,
                    generation = socksGeneration,
                    isGenerationLive = { generation -> generation == socksGeneration && !closed.get() },
                    isTrafficAllowed = ::isTrafficAllowed,
                    localAddresses = localAddresses,
                    byteBudget = socksByteBudget,
                    flowSchedulers = flowSchedulers,
                    relayExecutor = relayPool,
                    dialExecutor = relayPool,
                    onByteLimit = ::triggerSocksByteLimit,
                    onDiagnostic = { category -> diagnostics.record(category) },
                    onFailure = { peer, destination, reason ->
                        onFailedRequest(peer.hostAddress ?: "unknown", socksDestination(destination), reason)
                    },
                    onTunnelStarted = { _, _ ->
                        activeStreams.incrementAndGet()
                        onEvent(ProxyEvent.TunnelStarted)
                    },
                    onTunnelTerminal = {
                        activeStreams.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
                    },
                )
                val bound = checkNotNull(listener).start()
                socksListener = listener
                socksPort = bound.port
                diagnostics.record("socks5_started")
            } catch (failure: Exception) {
                runCatching { listener?.close() }
                runCatching { engine.close() }
                diagnostics.record("socks5_start_failed")
            }
        }
    }

    private fun triggerSocksByteLimit() {
        runCatching { monitor.execute { triggerByteLimit() } }
    }

    private fun stopSocks5() {
        synchronized(socksLock) {
            val current = socksListener ?: return
            socksListener = null
            socksPort = null
            runCatching { current.close() }
        }
    }

    private val socksGuestApproval = Socks5GuestApproval { peer, _ ->
        if (!binding.containsPeer(peer)) {
            diagnostics.record("socks_guest_outside_subnet")
            null
        } else when (access.authorize(peer)) {
            PeerAccessDecision.Allowed, PeerAccessDecision.Approved -> object : Socks5GuestLease {
                private val leaseClosed = AtomicBoolean(false)

                override fun isValid(): Boolean =
                    !leaseClosed.get() && !closed.get() &&
                        (!requireGuestApproval || access.state().peerApproved)

                override fun close() {
                    if (leaseClosed.compareAndSet(false, true)) access.complete(peer)
                }
            }
            PeerAccessDecision.PendingApproval -> {
                onEvent(ProxyEvent.AccessChanged)
                null
            }
            PeerAccessDecision.PeerNotAllowed -> null
        }
    }

    private val socksByteBudget = object : Socks5ByteBudget {
        override fun reserve(
            peerAddress: InetAddress,
            destination: Socks5Endpoint,
            direction: Socks5TrafficDirection,
            payloadBytes: Int,
        ): Socks5ByteReservation? {
            if (payloadBytes <= 0 || !reserveExactBytes(payloadBytes)) return null
            return object : Socks5ByteReservation {
                private val committed = AtomicBoolean(false)

                override fun commit() {
                    if (!committed.compareAndSet(false, true)) return
                    if (direction == Socks5TrafficDirection.TO_INTERNET) {
                        bytesToInternet.addAndGet(payloadBytes.toLong())
                    } else {
                        bytesFromInternet.addAndGet(payloadBytes.toLong())
                    }
                    onGuestBytes(
                        peerAddress.hostAddress ?: "unknown",
                        socksDestination(destination),
                        payloadBytes,
                    )
                }

                override fun close() {
                    if (!committed.get() && byteLimit != null) {
                        remainingBytes.addAndGet(payloadBytes.toLong())
                    }
                }
            }
        }
    }

    private fun socksDestination(endpoint: Socks5Endpoint): String = when (val address = endpoint.address) {
        is Socks5Address.Ip -> "${address.value.hostAddress}:${endpoint.port}"
        is Socks5Address.Domain -> "${address.value}:${endpoint.port}"
    }

    fun snapshot(): ProxySnapshot = ProxySnapshot(
        activeStreams = activeStreams.get(),
        bytesToInternet = bytesToInternet.get(),
        bytesFromInternet = bytesFromInternet.get(),
        byteLimitReached = byteLimitReached.get(),
        trafficEnabled = isTrafficAllowed(),
        access = access.state(),
        diagnostics = diagnostics.snapshot(),
        socks5Enabled = socks5ForwardingEnabled.get(),
        socksPort = socksPort,
    )

    fun isListenerReady(): Boolean {
        val current = listener ?: return false
        return !closed.get() && !trafficStopped.get() && current.isBound && !current.isClosed && binding.stillOwned() &&
            (masqueServerConfiguration == null || masqueBridge?.isReady() == true)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        stopSocks5()
        diagnostics.record("proxy_stopped")
        stopForwarding()
        monitor.shutdownNow()
        handlerPool.shutdownNow()
        dnsPool.shutdownNow()
        relayPool.shutdownNow()
        awaitShutdown(handlerPool)
        awaitShutdown(dnsPool)
        awaitShutdown(relayPool)
        access.clear()
        streamPermits.drainPermits()
    }

    fun stopForwarding() {
        trafficStopped.set(true)
        trafficEnabled.set(false)
        masqueBridge?.let { bridge ->
            masqueBridge = null
            runCatching { bridge.close() }
        }
        stopSocks5()
        runCatching { listener?.close() }
        flowSchedulers.cancelAll()
        sockets.toList().forEach(::closeSocket)
    }

    private fun startMasqueBridge() {
        val configuration = masqueServerConfiguration ?: return
        val datagramRoute = socksDatagramRoute
            ?: throw IllegalStateException("The selected MASQUE route is unavailable.")
        val generation = MasqueGeneration(socksGeneration)
        val isCurrent = { !closed.get() && !trafficStopped.get() && binding.stillOwned() }
        val sessionQuota = MasqueProxySessionQuota(streamPermits, activeStreams, ::isTrafficAllowed)
        val approvalGate = MasqueProxyApprovalGate(
            generation = generation,
            binding = binding,
            access = access,
            requireGuestApproval = requireGuestApproval,
            isCurrent = isCurrent,
            isTrafficAllowed = ::isTrafficAllowed,
            onApprovalChanged = { onEvent(ProxyEvent.AccessChanged) },
            onPeerOutsideSubnet = { diagnostics.record("masque_guest_outside_subnet") },
        )
        val byteBudget = MasqueProxyByteBudget(
            byteLimit = byteLimit,
            remainingBytes = remainingBytes,
            bytesToInternet = bytesToInternet,
            bytesFromInternet = bytesFromInternet,
            isTrafficAllowed = ::isTrafficAllowed,
            onGuestBytes = onGuestBytes,
            onByteLimit = ::triggerByteLimit,
        )
        val bridge = MasqueProxyBridge(
            configuration = configuration,
            bindAddress = binding.address,
            localAddresses = localAddresses,
            generation = generation,
            resolveHost = outboundNetwork::resolve,
            datagramRoute = datagramRoute,
            authorizePeer = approvalGate::authorize,
            sessionQuota = sessionQuota,
            isProxyCurrent = isCurrent,
            isProxyTrafficAllowed = ::isTrafficAllowed,
            reservePayload = byteBudget::reserve,
            onListenerFailure = {
                diagnostics.record("masque_listener_error")
                stopForwarding()
                onEvent(ProxyEvent.ListenerFailed)
            },
        )
        masqueBridge = bridge
        try {
            bridge.start()
            check(bridge.isReady()) { "The MASQUE listener did not pass its readiness check." }
        } catch (failure: Exception) {
            if (masqueBridge === bridge) masqueBridge = null
            bridge.close()
            throw failure
        }
    }

    private fun bindListener(): ServerSocket {
        val preferred = runCatching { newBoundSocket(preferredPort) }.getOrNull()
        return preferred ?: newBoundSocket(0)
    }

    private fun newBoundSocket(port: Int): ServerSocket = ServerSocket().apply {
        reuseAddress = true
        bind(InetSocketAddress(binding.address, port), MAX_STREAMS)
    }

    private fun acceptConnections() {
        while (!closed.get() && !trafficStopped.get()) {
            val client = try {
                listener?.accept() ?: return
            } catch (failure: IOException) {
                if (!closed.get() && !trafficStopped.get()) {
                    diagnostics.record("listener_error")
                    stopForwarding()
                    onEvent(ProxyEvent.ListenerFailed)
                }
                return
            }
            if (closed.get() || trafficStopped.get()) {
                closeSocket(client)
                return
            }
            if (!binding.stillOwned()) {
                diagnostics.record("hotspot_interface_lost")
                closeSocket(client)
                onEvent(ProxyEvent.HotspotInterfaceLost)
                close()
                return
            }
            if (!binding.containsPeer(client.inetAddress)) {
                diagnostics.record("guest_outside_subnet")
                respondUnavailable(client, "Requests are accepted only from this guest network.")
                closeSocket(client)
                continue
            }
            if (!streamPermits.tryAcquire()) {
                diagnostics.record("capacity_rejected")
                respondUnavailable(client, "The proxy is busy.")
                closeSocket(client)
                continue
            }
            sockets += client
            if (!isTrafficAllowed()) {
                if (!closed.get() && !trafficStopped.get()) {
                    respondUnavailable(client, "The proxy is temporarily unavailable. Wait for the upstream check, then retry.")
                }
                releaseClient(client)
                continue
            }
            try {
                handlerPool.execute { handle(client) }
            } catch (failure: RejectedExecutionException) {
                diagnostics.record("capacity_rejected")
                respondUnavailable(client, "The proxy is busy.")
                releaseClient(client)
            }
        }
    }

    private fun handle(client: Socket) {
        ProxyRequestHandler(
            client = client,
            outboundNetwork = outboundNetwork,
            localAddresses = localAddresses,
            access = access,
            diagnostics = diagnostics,
            onEvent = onEvent,
            isClosed = { closed.get() },
            isTrafficAllowed = ::isTrafficAllowed,
            isPlainHttpForwardingEnabled = plainHttpForwardingEnabled::get,
            flowSchedulers = flowSchedulers,
            dnsPool = dnsPool,
            relayPool = relayPool,
            registerSocket = ::registerSocket,
            releaseOutboundSocket = ::releaseOutboundSocket,
            reserveBytes = ::reserveBytes,
            limitExhausted = { byteLimit != null && remainingBytes.get() == 0L },
            onBytes = { toInternet, count ->
                if (toInternet) bytesToInternet.addAndGet(count.toLong()) else bytesFromInternet.addAndGet(count.toLong())
            },
            onGuestBytes = onGuestBytes,
            onFailedRequest = onFailedRequest,
            onByteLimit = ::triggerByteLimit,
            onClientComplete = ::releaseClient,
            onTunnelStarted = {
                activeStreams.incrementAndGet()
                onEvent(ProxyEvent.TunnelStarted)
            },
            onTunnelComplete = { tunnelClient, upstream, peerAddress ->
                completeRelay(tunnelClient, upstream, peerAddress, notifyAccessChange = true)
            },
            onHttpRequestStarted = ::startPlainHttpRelay,
            onHttpRequestComplete = { flow, requestClient, upstream, peerAddress, notifyAccessChange ->
                activePlainHttpRelays.remove(flow)
                completeRelay(requestClient, upstream, peerAddress, notifyAccessChange)
            },
        ).handle()
    }

    private fun startPlainHttpRelay(flow: ProxyFlow, client: Socket, upstream: Socket): Boolean {
        if (!plainHttpForwardingEnabled.get() || !isTrafficAllowed()) return false
        val relay = ActiveHttpRelay(client, upstream)
        activeStreams.incrementAndGet()
        activePlainHttpRelays[flow] = relay
        if (!plainHttpForwardingEnabled.get() || !isTrafficAllowed()) closePlainHttpRelay(flow, relay)
        return true
    }

    private fun closePlainHttpRelay(flow: ProxyFlow, relay: ActiveHttpRelay) {
        flowSchedulers.cancel(flow)
        closeSocket(relay.client)
        closeSocket(relay.upstream)
    }

    private fun completeRelay(client: Socket, upstream: Socket, peerAddress: InetAddress, notifyAccessChange: Boolean) {
        access.complete(peerAddress)
        sockets.remove(client)
        sockets.remove(upstream)
        closeSocket(client)
        closeSocket(upstream)
        streamPermits.release()
        activeStreams.decrementAndGet()
        if (notifyAccessChange) onEvent(ProxyEvent.AccessChanged)
    }

    private fun verifyBinding() {
        if (closed.get()) return
        if (!binding.stillOwned()) {
            diagnostics.record("hotspot_interface_lost")
            onEvent(ProxyEvent.HotspotInterfaceLost)
            close()
        } else if (requireVerification && System.nanoTime() - lastVerificationNanos.get() > VERIFICATION_MAX_AGE_NANOS) {
            diagnostics.record("source_check_expired")
            onEvent(ProxyEvent.ExternalProbeFailed)
            close()
        }
    }

    private fun isTrafficAllowed(): Boolean =
        !closed.get() && !trafficStopped.get() && !byteLimitReached.get() &&
            (byteLimit == null || remainingBytes.get() > 0L) && trafficEnabled.get() &&
            (!requireVerification || System.nanoTime() - lastVerificationNanos.get() <= VERIFICATION_MAX_AGE_NANOS)

    private fun reserveBytes(requested: Int): Int {
        if (byteLimit == null) return requested
        while (true) {
            val remaining = remainingBytes.get()
            if (remaining <= 0L) return 0
            val allowed = minOf(remaining, requested.toLong()).toInt()
            if (remainingBytes.compareAndSet(remaining, remaining - allowed)) return allowed
        }
    }

    private fun reserveExactBytes(requested: Int): Boolean {
        if (byteLimit == null) return true
        val amount = requested.toLong()
        while (true) {
            val remaining = remainingBytes.get()
            if (remaining < amount) return false
            if (remainingBytes.compareAndSet(remaining, remaining - amount)) return true
        }
    }

    private fun triggerByteLimit() {
        if (byteLimit != null && byteLimitReached.compareAndSet(false, true)) {
            diagnostics.record("session_limit_reached")
            stopForwarding()
            onEvent(ProxyEvent.ByteLimitReached)
        }
    }

    private fun releaseClient(client: Socket) {
        sockets.remove(client)
        closeSocket(client)
        streamPermits.release()
    }

    private fun registerSocket(socket: Socket): Boolean {
        if (!isTrafficAllowed()) return false
        sockets += socket
        if (isTrafficAllowed()) return true
        sockets.remove(socket)
        closeSocket(socket)
        return false
    }

    private fun releaseOutboundSocket(socket: Socket) {
        sockets.remove(socket)
        closeSocket(socket)
    }

    private fun respondUnavailable(socket: Socket, message: String) {
        runCatching {
            val body = message.toByteArray(Charsets.UTF_8)
            val headers = buildString {
                append("HTTP/1.1 503 Service Unavailable\r\n")
                append("Connection: close\r\n")
                append("Content-Type: text/plain; charset=utf-8\r\n")
                append("Content-Length: ").append(body.size).append("\r\n\r\n")
            }.toByteArray(Charsets.US_ASCII)
            socket.getOutputStream().apply {
                write(headers)
                write(body)
                flush()
            }
        }
    }

    private data class ActiveHttpRelay(val client: Socket, val upstream: Socket)

    private fun closeSocket(socket: Socket?) {
        if (socket == null) return
        runCatching { socket.close() }
    }

    private fun awaitShutdown(executor: ThreadPoolExecutor) {
        try {
            executor.awaitTermination(400, TimeUnit.MILLISECONDS)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun namedThreadFactory(prefix: String): ThreadFactory {
        val sequence = AtomicInteger(0)
        return ThreadFactory { work ->
            Thread(work, "$prefix-${sequence.incrementAndGet()}").apply { isDaemon = true }
        }
    }

    private companion object {
        const val MAX_STREAMS = 128
        const val VERIFICATION_MAX_AGE_NANOS = 60 * 1_000_000_000L
        val SOCKS5_UDP_PORTS = setOf(53, 443, 3478, 5349)
    }
}
