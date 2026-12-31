package com.github.darel919.net2share.proxy

import com.github.darel919.net2share.hotspot.HotspotInterfaceBinding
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
)

internal class HttpConnectProxy(
    private val binding: HotspotInterfaceBinding,
    private val localAddresses: Set<InetAddress>,
    private val outboundNetwork: OutboundNetwork,
    requireGuestApproval: Boolean,
    private val diagnostics: ProxyDiagnostics,
    private val onEvent: (ProxyEvent) -> Unit,
    private val preferredPort: Int = DEFAULT_PROXY_PORT,
    private val byteLimit: Long? = null,
    private val requireVerification: Boolean = false,
    plainHttpForwardingEnabled: Boolean = false,
    private val onGuestBytes: (peer: String, destination: String, bytes: Int) -> Unit = { _, _, _ -> },
    private val onFailedRequest: (peer: String, destination: String, reason: String) -> Unit = { _, _, _ -> },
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
        namedThreadFactory("net2share-proxy-handler"),
        ThreadPoolExecutor.AbortPolicy(),
    )
    private val relayPool = ThreadPoolExecutor(
        0,
        MAX_STREAMS * 2,
        60,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        namedThreadFactory("net2share-proxy-relay"),
        ThreadPoolExecutor.AbortPolicy(),
    )
    private val dnsPool = ThreadPoolExecutor(
        8,
        8,
        0,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(64),
        namedThreadFactory("net2share-proxy-dns"),
        ThreadPoolExecutor.AbortPolicy(),
    )
    private val monitor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
        namedThreadFactory("net2share-proxy-monitor"),
    )
    @Volatile private var listener: ServerSocket? = null

    fun start(): Int {
        check(!closed.get())
        val boundListener = bindListener()
        listener = boundListener
        val boundPort = boundListener.localPort
        Thread(::acceptConnections, "net2share-proxy-accept").apply {
            isDaemon = true
            start()
        }
        monitor.scheduleWithFixedDelay(::verifyBinding, 5, 5, TimeUnit.SECONDS)
        diagnostics.record("proxy_started")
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

    fun snapshot(): ProxySnapshot = ProxySnapshot(
        activeStreams = activeStreams.get(),
        bytesToInternet = bytesToInternet.get(),
        bytesFromInternet = bytesFromInternet.get(),
        byteLimitReached = byteLimitReached.get(),
        trafficEnabled = isTrafficAllowed(),
        access = access.state(),
        diagnostics = diagnostics.snapshot(),
    )

    fun isListenerReady(): Boolean {
        val current = listener ?: return false
        return !closed.get() && !trafficStopped.get() && current.isBound && !current.isClosed && binding.stillOwned()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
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
        runCatching { listener?.close() }
        flowSchedulers.cancelAll()
        sockets.toList().forEach(::closeSocket)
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
    }
}
