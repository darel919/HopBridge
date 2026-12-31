package com.github.darel919.hopbridge.proxy.socks

import com.github.darel919.hopbridge.proxy.DestinationAddressPolicy
import com.github.darel919.hopbridge.proxy.OutboundNetwork
import com.github.darel919.hopbridge.proxy.ProxyFlowSchedulers
import com.github.darel919.hopbridge.proxy.StaggeredAddressDialer
import com.github.darel919.hopbridge.proxy.datagram.Socks5DatagramAssociation
import com.github.darel919.hopbridge.proxy.datagram.Socks5DatagramEngine
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.BindException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class Socks5Listener(
    private val bindAddress: InetAddress,
    private val outboundNetwork: OutboundNetwork,
    private val datagramEngine: Socks5DatagramEngine,
    private val guestApproval: Socks5GuestApproval,
    private val generation: Long,
    private val isGenerationLive: (Long) -> Boolean,
    private val isTrafficAllowed: () -> Boolean,
    private val localAddresses: Set<InetAddress>,
    private val byteBudget: Socks5ByteBudget,
    private val flowSchedulers: ProxyFlowSchedulers,
    private val relayExecutor: Executor,
    private val dialExecutor: ThreadPoolExecutor,
    private val tcpDestinationPolicy: Socks5TcpDestinationPolicy = PublicSocks5TcpDestinationPolicy,
    private val preferredPort: Int = DEFAULT_PORT,
    private val onByteLimit: () -> Unit,
    private val onDiagnostic: (String) -> Unit,
    private val onFailure: (InetAddress, Socks5Endpoint, String) -> Unit = { _, _, _ -> },
    private val onTunnelStarted: (InetAddress, Socks5Endpoint) -> Unit = { _, _ -> },
    private val onTunnelTerminal: (Socks5TcpRelayTermination) -> Unit = {},
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val activeSockets = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()
    private val sessionSlots = Semaphore(MAX_SESSIONS)
    private val sessionPool = ThreadPoolExecutor(
        0,
        MAX_SESSIONS,
        SESSION_KEEP_ALIVE_SECONDS,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        namedThreadFactory("hopbridge-socks5-session"),
        ThreadPoolExecutor.AbortPolicy(),
    )
    private val dnsPool = ThreadPoolExecutor(
        DNS_WORKERS,
        DNS_WORKERS,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(DNS_QUEUE_CAPACITY),
        namedThreadFactory("hopbridge-socks5-dns"),
        ThreadPoolExecutor.AbortPolicy(),
    )
    private val addressDialer = StaggeredAddressDialer(outboundNetwork, dialExecutor)
    @Volatile private var listener: ServerSocket? = null

    init {
        require(!bindAddress.isAnyLocalAddress)
        require(generation > 0L)
        require(preferredPort in 0..65535)
        require(datagramEngine.guestBindAddress == bindAddress)
    }

    @Synchronized
    fun start(): InetSocketAddress {
        check(!closed.get())
        check(listener == null)
        val server = bindServer()
        listener = server
        Thread(::acceptConnections, "hopbridge-socks5-accept").apply {
            isDaemon = true
            start()
        }
        return server.localSocketAddress as InetSocketAddress
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { listener?.close() }
        activeSockets.toList().forEach(::closeSocket)
        sessionPool.shutdownNow()
        dnsPool.shutdownNow()
        datagramEngine.close()
    }

    private fun bindServer(): ServerSocket {
        val preferred = ServerSocket()
        try {
            preferred.reuseAddress = false
            preferred.bind(InetSocketAddress(bindAddress, preferredPort))
            return preferred
        } catch (failure: BindException) {
            runCatching { preferred.close() }
            if (preferredPort == 0) throw failure
        } catch (failure: IOException) {
            runCatching { preferred.close() }
            throw failure
        }
        val fallback = ServerSocket()
        try {
            fallback.reuseAddress = false
            fallback.bind(InetSocketAddress(bindAddress, 0))
            return fallback
        } catch (failure: IOException) {
            runCatching { fallback.close() }
            throw failure
        }
    }

    private fun acceptConnections() {
        while (!closed.get()) {
            val client = try {
                listener?.accept() ?: return
            } catch (failure: IOException) {
                if (!closed.get()) record("socks_listener_failure")
                return
            }
            runCatching { client.tcpNoDelay = true }
            if (!sessionSlots.tryAcquire()) {
                record("socks_session_capacity_rejected")
                closeSocket(client)
                continue
            }
            activeSockets += client
            try {
                sessionPool.execute { handleSession(client) }
            } catch (failure: RejectedExecutionException) {
                activeSockets.remove(client)
                closeSocket(client)
                sessionSlots.release()
                record("socks_session_capacity_rejected")
            }
        }
    }

    private fun handleSession(client: Socket) {
        val peerAddress = client.inetAddress
        var lease: Socks5GuestLease? = null
        var upstream: Socket? = null
        var association: Socks5DatagramAssociation? = null
        var handedToTunnel = false
        val finished = AtomicBoolean(false)
        fun finishSession() {
            if (!finished.compareAndSet(false, true)) return
            association?.close()
            upstream?.let(::closeTrackedSocket)
            closeTrackedSocket(client)
            runCatching { lease?.close() }
            sessionSlots.release()
        }
        try {
            val currentLease = guestApproval.acquire(peerAddress, generation)
            lease = currentLease
            if (currentLease == null) {
                record("socks_approval_required")
                return
            }
            if (!sessionIsActive(currentLease)) return
            val input = client.getInputStream()
            val deadlineInput = Socks5DeadlineInputStream(client, input, System.nanoTime() + HANDSHAKE_TIMEOUT_NANOS)
            val greeting = Socks5WireCodec.readGreeting(deadlineInput)
            if (greeting is Socks5DecodeResult.Rejected) {
                writeMethod(client, Socks5WireCodec.METHOD_NO_ACCEPTABLE)
                record("socks_invalid_greeting")
                return
            }
            val selected = Socks5WireCodec.selectNoAuthenticationMethod(
                (greeting as Socks5DecodeResult.Decoded).value,
            )
            writeMethod(client, selected)
            if (selected == Socks5WireCodec.METHOD_NO_ACCEPTABLE) {
                record("socks_authentication_unsupported")
                return
            }
            if (!sessionIsActive(currentLease)) return
            val request = Socks5WireCodec.readRequest(deadlineInput)
            if (request is Socks5DecodeResult.Rejected) {
                writeFailureReply(client, decodeReplyCode(request.error))
                record("socks_invalid_request")
                return
            }
            val decodedRequest = (request as Socks5DecodeResult.Decoded).value
            when (decodedRequest.command) {
                Socks5Command.CONNECT -> {
                    val outcome = handleConnect(client, peerAddress, currentLease, decodedRequest, ::finishSession) { connected ->
                        upstream = connected
                    }
                    handedToTunnel = outcome.handedToTunnel
                }
                Socks5Command.UDP_ASSOCIATE -> {
                    association = handleUdpAssociate(client, peerAddress, currentLease, decodedRequest)
                }
                else -> {
                    writeFailureReply(client, Socks5WireCodec.REPLY_COMMAND_NOT_SUPPORTED)
                    record("socks_command_unsupported")
                }
            }
        } catch (failure: SocketTimeoutException) {
            record("socks_negotiation_timeout")
        } catch (failure: IOException) {
            if (!closed.get()) record("socks_connection_failure")
        } catch (failure: RuntimeException) {
            record("socks_session_failure")
        } finally {
            if (!handedToTunnel) finishSession()
        }
    }

    private fun handleConnect(
        client: Socket,
        peerAddress: InetAddress,
        lease: Socks5GuestLease,
        request: Socks5Request,
        onRelayComplete: () -> Unit,
        onUpstreamSocket: (Socket) -> Unit,
    ): ConnectOutcome {
        if (request.endpoint.port == 0) {
            writeFailureReply(client, Socks5WireCodec.REPLY_GENERAL_FAILURE)
            return ConnectOutcome(null, false)
        }
        val resolved = resolve(request.endpoint)
        if (resolved.addresses == null) {
            writeFailureReply(client, resolved.replyCode)
            reportFailure(peerAddress, request.endpoint, resolved.failureReason)
            return ConnectOutcome(null, false)
        }
        if (resolved.addresses.any { !DestinationAddressPolicy.accepts(it, localAddresses) } ||
            resolved.addresses.any { !tcpDestinationPolicy.allows(request.endpoint, it) }
        ) {
            writeFailureReply(client, Socks5WireCodec.REPLY_RULESET_DENIED)
            record("socks_destination_denied")
            reportFailure(peerAddress, request.endpoint, "Destination blocked")
            return ConnectOutcome(null, false)
        }
        val dial = connect(resolved.addresses, request.endpoint.port, lease)
        val socket = dial.socket
        if (socket == null) {
            writeFailureReply(client, dial.replyCode)
            reportFailure(peerAddress, request.endpoint, dial.failureReason)
            return ConnectOutcome(null, false)
        }
        onUpstreamSocket(socket)
        socket.soTimeout = SOCKET_READ_TIMEOUT_MILLIS
        client.soTimeout = SOCKET_READ_TIMEOUT_MILLIS
        val relay = createTcpRelay(client, socket, peerAddress, request.endpoint, lease, onRelayComplete)
        if (!relay.reserve()) {
            closeTrackedSocket(socket)
            writeFailureReply(client, Socks5WireCodec.REPLY_GENERAL_FAILURE)
            record("socks_relay_capacity_rejected")
            return ConnectOutcome(null, false)
        }
        try {
            writeReply(client, Socks5WireCodec.REPLY_SUCCEEDED, socket.localAddress, socket.localPort)
        } catch (failure: IOException) {
            relay.abortBeforeCommit()
            closeTrackedSocket(socket)
            return ConnectOutcome(null, false)
        }
        if (!relay.commit()) {
            relay.abortBeforeCommit()
            closeTrackedSocket(socket)
            record("socks_relay_start_failed")
            return ConnectOutcome(null, false)
        }
        runCatching { onTunnelStarted(peerAddress, request.endpoint) }
            .onFailure { record("socks_tunnel_callback_failed") }
        record("socks_connect_started")
        return ConnectOutcome(socket, true)
    }

    private fun createTcpRelay(
        client: Socket,
        upstream: Socket,
        peerAddress: InetAddress,
        destination: Socks5Endpoint,
        lease: Socks5GuestLease,
        onRelayComplete: () -> Unit,
    ): Socks5TcpRelay = Socks5TcpRelay(
        client = client,
        upstream = upstream,
        peerAddress = peerAddress,
        destination = destination,
        relayExecutor = relayExecutor,
        flowSchedulers = flowSchedulers,
        byteBudget = byteBudget,
        isActive = { sessionIsActive(lease) },
        onByteLimit = onByteLimit,
        onComplete = onRelayComplete,
        onTerminal = { termination ->
            runCatching { onTunnelTerminal(termination) }
            record(termination.diagnosticCategory())
        },
    )

    private fun handleUdpAssociate(
        client: Socket,
        peerAddress: InetAddress,
        lease: Socks5GuestLease,
        request: Socks5Request,
    ): Socks5DatagramAssociation? {
        val requestedPort = validateRequestedUdpPeer(request.endpoint, peerAddress)
        if (requestedPort == null) {
            writeFailureReply(client, Socks5WireCodec.REPLY_RULESET_DENIED)
            record("socks_udp_peer_denied")
            return null
        }
        val currentAssociation = datagramEngine.createAssociation(
            peerAddress = peerAddress,
            requestedClientPort = requestedPort,
            isActive = { sessionIsActive(lease) },
        )
        if (currentAssociation == null) {
            writeFailureReply(client, Socks5WireCodec.REPLY_GENERAL_FAILURE)
            record("socks_udp_association_rejected")
            return null
        }
        try {
            writeReply(
                client,
                Socks5WireCodec.REPLY_SUCCEEDED,
                currentAssociation.endpoint.address,
                currentAssociation.endpoint.port,
            )
        } catch (failure: IOException) {
            currentAssociation.close()
            return null
        }
        record("socks_udp_association_started")
        monitorControlConnection(client, lease)
        return currentAssociation
    }

    private fun monitorControlConnection(client: Socket, lease: Socks5GuestLease) {
        val input = client.getInputStream()
        client.soTimeout = CONTROL_POLL_TIMEOUT_MILLIS
        while (sessionIsActive(lease)) {
            try {
                if (input.read() < 0) return
                record("socks_udp_control_data")
                return
            } catch (failure: SocketTimeoutException) {
                continue
            } catch (failure: IOException) {
                return
            }
        }
    }

    private fun validateRequestedUdpPeer(endpoint: Socks5Endpoint, peerAddress: InetAddress): Int? {
        val address = endpoint.address
        if (address !is Socks5Address.Ip) return null
        if (!address.value.isAnyLocalAddress && !sameAddress(address.value, peerAddress)) return null
        return endpoint.port
    }

    private fun resolve(endpoint: Socks5Endpoint): ResolveOutcome {
        when (val address = endpoint.address) {
            is Socks5Address.Ip -> return ResolveOutcome(listOf(address.value), 0, "")
            is Socks5Address.Domain -> if (!isValidDomain(address.value)) {
                return ResolveOutcome(null, Socks5WireCodec.REPLY_RULESET_DENIED, "Invalid destination")
            }
        }
        val host = (endpoint.address as Socks5Address.Domain).value
        val lookup: Future<List<InetAddress>> = try {
            dnsPool.submit<List<InetAddress>> { outboundNetwork.resolve(host) }
        } catch (failure: RejectedExecutionException) {
            record("socks_dns_capacity_rejected")
            return ResolveOutcome(null, Socks5WireCodec.REPLY_HOST_UNREACHABLE, "DNS capacity rejected")
        }
        val addresses = try {
            lookup.get(DNS_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (failure: java.util.concurrent.TimeoutException) {
            lookup.cancel(true)
            return ResolveOutcome(null, Socks5WireCodec.REPLY_TTL_EXPIRED, "DNS timeout")
        } catch (failure: Exception) {
            return ResolveOutcome(null, Socks5WireCodec.REPLY_HOST_UNREACHABLE, "DNS failed")
        }
        if (addresses.isEmpty() || addresses.size > MAX_DNS_ADDRESSES) {
            return ResolveOutcome(null, Socks5WireCodec.REPLY_HOST_UNREACHABLE, "DNS failed")
        }
        return ResolveOutcome(addresses.distinctBy { it.hostAddress }, 0, "")
    }

    private fun connect(
        addresses: List<InetAddress>,
        port: Int,
        lease: Socks5GuestLease,
    ): DialOutcome {
        if (!sessionIsActive(lease)) {
            return DialOutcome(null, Socks5WireCodec.REPLY_NETWORK_UNREACHABLE, "Session ended")
        }
        val result = addressDialer.connect(
            candidates = addresses,
            port = port,
            timeoutMillis = CONNECT_TIMEOUT_MILLIS,
            isCancelled = { !sessionIsActive(lease) },
            registerSocket = ::registerSocket,
            releaseSocket = ::closeTrackedSocket,
        )
        val socket = result.socket ?: return DialOutcome(
            null,
            if (result.timedOut) Socks5WireCodec.REPLY_TTL_EXPIRED else Socks5WireCodec.REPLY_HOST_UNREACHABLE,
            if (result.timedOut) "Connect timeout" else "Connect failed",
        )
        if (!sessionIsActive(lease)) {
            closeTrackedSocket(socket)
            return DialOutcome(null, Socks5WireCodec.REPLY_NETWORK_UNREACHABLE, "Session ended")
        }
        return DialOutcome(socket, Socks5WireCodec.REPLY_SUCCEEDED, "")
    }

    private fun sessionIsActive(lease: Socks5GuestLease): Boolean {
        if (closed.get()) return false
        val generationLive = runCatching { isGenerationLive(generation) }.getOrDefault(false)
        val trafficAllowed = runCatching(isTrafficAllowed).getOrDefault(false)
        val approved = runCatching(lease::isValid).getOrDefault(false)
        return generationLive && trafficAllowed && approved
    }

    private fun registerSocket(socket: Socket): Boolean {
        if (closed.get()) {
            closeSocket(socket)
            return false
        }
        activeSockets += socket
        if (!closed.get()) return true
        activeSockets.remove(socket)
        closeSocket(socket)
        return false
    }

    private fun closeTrackedSocket(socket: Socket) {
        activeSockets.remove(socket)
        closeSocket(socket)
    }

    private fun closeSocket(socket: Socket) {
        runCatching { socket.close() }
    }

    private fun writeMethod(client: Socket, method: Int) {
        client.getOutputStream().apply {
            write(Socks5WireCodec.encodeMethodSelection(method))
            flush()
        }
    }

    private fun writeFailureReply(client: Socket, replyCode: Int) {
        writeReply(client, replyCode, InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0)), 0)
    }

    private fun writeReply(client: Socket, replyCode: Int, address: InetAddress, port: Int) {
        val validAddress = when (address) {
            is Inet4Address, is Inet6Address -> address
            else -> InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0))
        }
        client.getOutputStream().apply {
            write(Socks5WireCodec.encodeReply(Socks5Reply(replyCode, Socks5Endpoint(Socks5Address.Ip(validAddress), port))))
            flush()
        }
    }

    private fun decodeReplyCode(error: Socks5DecodeError): Int = when (error) {
        Socks5DecodeError.UNSUPPORTED_ADDRESS_TYPE -> Socks5WireCodec.REPLY_ADDRESS_TYPE_NOT_SUPPORTED
        else -> Socks5WireCodec.REPLY_GENERAL_FAILURE
    }

    private fun isValidDomain(host: String): Boolean {
        val normalized = host.removeSuffix(".")
        if (normalized.isEmpty() || normalized.length > MAX_DOMAIN_LENGTH) return false
        return normalized.split('.').all { label ->
            label.isNotEmpty() && label.length <= MAX_DOMAIN_LABEL_LENGTH &&
                label.first().isLetterOrDigit() && label.last().isLetterOrDigit() &&
                label.all { it.isLetterOrDigit() || it == '-' }
        }
    }

    private fun sameAddress(first: InetAddress, second: InetAddress): Boolean {
        fun canonical(address: InetAddress): ByteArray {
            val bytes = address.address
            return if (bytes.size == 16 && bytes.take(10).all { it == 0.toByte() } &&
                bytes[10] == 0xff.toByte() && bytes[11] == 0xff.toByte()
            ) bytes.copyOfRange(12, 16) else bytes
        }
        return canonical(first).contentEquals(canonical(second))
    }

    private fun reportFailure(peerAddress: InetAddress, destination: Socks5Endpoint, reason: String) {
        runCatching { onFailure(peerAddress, destination, reason) }
    }

    private fun record(category: String) {
        runCatching { onDiagnostic(category) }
    }

    private data class ConnectOutcome(val socket: Socket?, val handedToTunnel: Boolean)
    private data class ResolveOutcome(val addresses: List<InetAddress>?, val replyCode: Int, val failureReason: String)
    private data class DialOutcome(val socket: Socket?, val replyCode: Int, val failureReason: String)

    private companion object {
        const val DEFAULT_PORT = 1080
        const val MAX_SESSIONS = 16
        const val SESSION_KEEP_ALIVE_SECONDS = 30L
        const val DNS_WORKERS = 2
        const val DNS_QUEUE_CAPACITY = 32
        const val DNS_TIMEOUT_MILLIS = 3_000L
        const val MAX_DNS_ADDRESSES = 32
        const val MAX_DOMAIN_LENGTH = 253
        const val MAX_DOMAIN_LABEL_LENGTH = 63
        const val HANDSHAKE_TIMEOUT_NANOS = 10_000_000_000L
        const val CONNECT_TIMEOUT_MILLIS = 10_000
        const val SOCKET_READ_TIMEOUT_MILLIS = 1_000
        const val CONTROL_POLL_TIMEOUT_MILLIS = 250
    }
}

private class Socks5DeadlineInputStream(
    private val socket: Socket,
    input: InputStream,
    private val deadlineNanos: Long,
) : FilterInputStream(input) {
    override fun read(): Int {
        updateTimeout()
        return super.read()
    }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        updateTimeout()
        return super.read(bytes, offset, length)
    }

    private fun updateTimeout() {
        val remaining = deadlineNanos - System.nanoTime()
        if (remaining <= 0L) throw SocketTimeoutException("SOCKS5 negotiation deadline exceeded")
        socket.soTimeout = ((remaining + 999_999L) / 1_000_000L).coerceAtLeast(1L).toInt()
    }
}

private fun Socks5TcpRelayTermination.diagnosticCategory(): String = when (this) {
    Socks5TcpRelayTermination.ORDERLY_EOF -> "socks_tunnel_orderly_eof"
    Socks5TcpRelayTermination.CLIENT_RESET -> "socks_tunnel_client_reset"
    Socks5TcpRelayTermination.UPSTREAM_RESET -> "socks_tunnel_upstream_reset"
    Socks5TcpRelayTermination.IDLE_TIMEOUT -> "socks_tunnel_idle_timeout"
    Socks5TcpRelayTermination.HALF_CLOSE_TIMEOUT -> "socks_tunnel_half_close_timeout"
    Socks5TcpRelayTermination.BYTE_LIMIT -> "socks_tunnel_byte_limit"
    Socks5TcpRelayTermination.LOCAL_CANCEL -> "socks_tunnel_local_cancel"
    Socks5TcpRelayTermination.RELAY_FAILURE -> "socks_tunnel_failure"
}

private fun namedThreadFactory(name: String): ThreadFactory = ThreadFactory { task ->
    Thread(task, name).apply { isDaemon = true }
}
