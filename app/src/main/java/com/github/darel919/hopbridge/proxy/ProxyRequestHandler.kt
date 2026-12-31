package com.github.darel919.hopbridge.proxy

import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ThreadPoolExecutor

internal class ProxyRequestHandler(
    private val client: Socket,
    private val outboundNetwork: OutboundNetwork,
    private val localAddresses: Set<InetAddress>,
    private val access: PeerAccessController,
    private val diagnostics: ProxyDiagnostics,
    private val onEvent: (ProxyEvent) -> Unit,
    private val isClosed: () -> Boolean,
    private val isTrafficAllowed: () -> Boolean,
    private val isPlainHttpForwardingEnabled: () -> Boolean,
    private val flowSchedulers: ProxyFlowSchedulers,
    private val dnsPool: ThreadPoolExecutor,
    private val relayPool: ThreadPoolExecutor,
    private val registerSocket: (Socket) -> Boolean,
    private val releaseOutboundSocket: (Socket) -> Unit,
    private val reserveBytes: (Int) -> Int,
    private val limitExhausted: () -> Boolean,
    private val onBytes: (Boolean, Int) -> Unit,
    private val onGuestBytes: (peer: String, destination: String, bytes: Int) -> Unit,
    private val onFailedRequest: (peer: String, destination: String, reason: String) -> Unit,
    private val onByteLimit: () -> Unit,
    private val onClientComplete: (Socket) -> Unit,
    private val onTunnelStarted: () -> Unit,
    private val onTunnelComplete: (Socket, Socket, InetAddress) -> Unit,
    private val onHttpRequestStarted: (ProxyFlow, Socket, Socket) -> Boolean,
    private val onHttpRequestComplete: (ProxyFlow, Socket, Socket, InetAddress, Boolean) -> Unit,
) {
    private val guestAddress = client.inetAddress?.hostAddress.orEmpty()
    private val vettedDestinations = VettedDestinationResolver(outboundNetwork, dnsPool, localAddresses)
    private val addressDialer = StaggeredAddressDialer(outboundNetwork, relayPool)

    fun handle() {
        var outbound: Socket? = null
        var relayFlow: ProxyFlow? = null
        var httpRelayRegistered = false
        var tunnelStarted = false
        var responseStarted = false
        var accessAuthorized = false
        try {
            client.soTimeout = HEADER_TIMEOUT_MILLIS
            val clientInput = BufferedInputStream(client.getInputStream())
            val headerBytes = ConnectRequestParser.readHeaderBlock(clientInput, HEADER_TIMEOUT_MILLIS.toLong())
            if (headerBytes == null) {
                diagnostics.record("header_limit_or_eof")
                respond(client, 400, "Bad Request", "The CONNECT headers were incomplete or too large.")
                return
            }
            if (!isTrafficAllowed()) {
                diagnostics.record("source_check_pending")
                respond(client, 503, "Service Unavailable", "The external source check is not ready yet.")
                return
            }
            if (PlainHttpRequestParser.isCandidate(headerBytes)) {
                if (!isPlainHttpForwardingEnabled()) {
                    diagnostics.record("plain_http_disabled")
                    recordFailure("HTTP request", "Plain HTTP off")
                    respond(client, 405, "Method Not Allowed", "Public HTTP forwarding is disabled by the owner.")
                    return
                }
                when (val parsed = PlainHttpRequestParser.parse(headerBytes)) {
                    is PlainHttpParseResult.Rejected -> {
                        diagnostics.record(parsed.category)
                        respond(client, parsed.status, reason(parsed.status), reasonBody(parsed.status))
                        return
                    }
                    is PlainHttpParseResult.Valid -> {
                        val request = parsed.request
                        val destination = "${request.host}:${request.port}"
                        if (!authorizePeer(destination)) return
                        accessAuthorized = true
                        outbound = connectToRequestDestination(request.host, request.port)
                        if (outbound == null) return
                        client.soTimeout = SOCKET_READ_TIMEOUT_MILLIS
                        outbound.soTimeout = SOCKET_READ_TIMEOUT_MILLIS
                        val flow = ProxyFlow()
                        relayFlow = flow
                        if (!onHttpRequestStarted(flow, client, outbound)) return
                        httpRelayRegistered = true
                        tunnelStarted = startPlainHttpRelay(request, clientInput, outbound, flow)
                        if (tunnelStarted) {
                            relayFlow = null
                            outbound = null
                        }
                    }
                }
            } else {
                when (val parsed = ConnectRequestParser.parse(headerBytes)) {
                    is ConnectParseResult.Rejected -> {
                        diagnostics.record(parsed.category)
                        respond(client, parsed.status, reason(parsed.status), reasonBody(parsed.status))
                    }
                    is ConnectParseResult.Valid -> {
                        val request = parsed.request
                        val destination = "${request.host}:${request.port}"
                        if (request.port !in ALLOWED_CONNECT_PORTS) {
                            diagnostics.record("destination_denied")
                            recordFailure(destination, "Port blocked")
                            respond(client, 403, "Forbidden", "Only allowed public TCP CONNECT ports are permitted.")
                            return
                        }
                        if (!authorizePeer(destination)) return
                        accessAuthorized = true
                        outbound = connectToRequestDestination(request.host, request.port)
                        if (outbound == null) return
                        client.soTimeout = SOCKET_READ_TIMEOUT_MILLIS
                        outbound.soTimeout = SOCKET_READ_TIMEOUT_MILLIS
                        val relay = createTunnelRelay(
                            client,
                            clientInput,
                            outbound,
                            request.host,
                            destination,
                            client.inetAddress,
                        )
                        if (relay.reserve() == ProxyTunnelRelayReservation.REJECTED) {
                            diagnostics.record("relay_capacity_rejected")
                            recordFailure(destination, "Proxy busy")
                            respond(client, 503, "Service Unavailable", "The proxy is busy.")
                            return
                        }
                        try {
                            responseStarted = true
                            client.getOutputStream().apply {
                                write(CONNECT_ESTABLISHED)
                                flush()
                            }
                        } catch (failure: IOException) {
                            relay.abortBeforeCommit()
                            throw failure
                        } catch (failure: RuntimeException) {
                            relay.abortBeforeCommit()
                            throw failure
                        }
                        runCatching { onTunnelStarted() }
                            .onFailure { diagnostics.record("tunnel_start_callback_failed") }
                        if (relay.commit()) {
                            tunnelStarted = true
                            outbound = null
                        } else {
                            relay.abortBeforeCommit()
                            diagnostics.record("relay_start_failed_after_commit")
                            recordFailure(destination, "Proxy busy")
                            val upstream = outbound
                            tunnelStarted = true
                            outbound = null
                            if (upstream != null) onTunnelComplete(client, upstream, client.inetAddress)
                        }
                    }
                }
            }
        } catch (failure: SocketTimeoutException) {
            diagnostics.record("request_timeout")
            if (!responseStarted) respond(client, 504, "Gateway Timeout", "The request timed out.")
        } catch (failure: IOException) {
            if (!isClosed()) diagnostics.record("connection_failure")
        } catch (failure: RuntimeException) {
            diagnostics.record("request_failure")
            if (!responseStarted) respond(client, 502, "Bad Gateway", "The proxy could not complete the request.")
        } finally {
            if (!tunnelStarted) {
                val flow = relayFlow
                val upstream = outbound
                if (httpRelayRegistered && flow != null && upstream != null) {
                    flowSchedulers.cancel(flow)
                    onHttpRequestComplete(flow, client, upstream, client.inetAddress, true)
                } else {
                    flow?.let(flowSchedulers::cancel)
                    upstream?.let(releaseOutboundSocket)
                    if (accessAuthorized) {
                        access.complete(client.inetAddress)
                        onEvent(ProxyEvent.AccessChanged)
                    }
                    onClientComplete(client)
                }
            }
        }
    }

    private fun authorizePeer(destination: String): Boolean = when (access.authorize(client.inetAddress)) {
        PeerAccessDecision.Allowed -> {
            diagnostics.record("guest_request_allowed")
            true
        }
        PeerAccessDecision.PendingApproval -> {
            diagnostics.record("approval_required")
            recordFailure(destination, "Needs approval")
            onEvent(ProxyEvent.AccessChanged)
            respond(client, 503, "Service Unavailable", "Ask the host to approve this guest network address, then retry.")
            false
        }
        PeerAccessDecision.PeerNotAllowed -> {
            diagnostics.record("guest_not_allowed")
            recordFailure(destination, "Another guest active")
            respond(client, 403, "Forbidden", "This session is waiting for or serving another guest address.")
            false
        }
        PeerAccessDecision.Approved -> {
            diagnostics.record("guest_approval_used")
            true
        }
    }

    private fun connectToRequestDestination(host: String, port: Int): Socket? {
        val destination = "$host:$port"
        val destinations = resolveAllowedDestinations(host, port) ?: return null
        val connection = connectToDestination(destinations, port)
        val socket = connection.socket
        if (socket != null) return socket
        diagnostics.record("upstream_failure")
        if (connection.timedOut) {
            recordFailure(destination, "Connect timeout")
            respond(client, 504, "Gateway Timeout", "The upstream connection timed out.")
        } else {
            recordFailure(destination, "Connect failed")
            respond(client, 502, "Bad Gateway", "The upstream connection failed.")
        }
        return null
    }

    private fun resolveAllowedDestinations(host: String, port: Int): List<InetAddress>? = when (val resolution = vettedDestinations.resolve(host)) {
        is DestinationResolution.Allowed -> resolution.addresses
        DestinationResolution.Blocked -> {
            diagnostics.record("destination_denied")
            recordFailure("$host:$port", "Destination blocked")
            respond(client, 403, "Forbidden", "This destination is not allowed.")
            null
        }
        DestinationResolution.TimedOut -> {
            diagnostics.record("request_timeout")
            recordFailure("$host:$port", "DNS timeout")
            respond(client, 504, "Gateway Timeout", "Destination lookup timed out.")
            null
        }
        DestinationResolution.Failed -> {
            diagnostics.record("upstream_failure")
            recordFailure("$host:$port", "DNS failed")
            respond(client, 502, "Bad Gateway", "Destination lookup failed.")
            null
        }
    }

    private fun startPlainHttpRelay(
        request: PlainHttpForwardRequest,
        clientInput: BufferedInputStream,
        upstream: Socket,
        flow: ProxyFlow,
    ): Boolean {
        if (!isTrafficAllowed() || !isPlainHttpForwardingEnabled()) return false
        val requestBytes = request.toUpstreamBytes()
        val accountBytes = byteAccountant(request.host)
        if (!forwardPlainHttpRequest(requestBytes, upstream, flow, accountBytes)) return false
        ProxyHttpResponseRelay(
            client = client,
            upstream = upstream,
            method = request.method,
            webSocketHandshake = request.webSocketHandshake,
            relayExecutor = relayPool,
            flow = flow,
            flowSchedulers = flowSchedulers,
            isClosed = isClosed,
            isTrafficAllowed = isTrafficAllowed,
            reserveBytes = reserveBytes,
            limitExhausted = limitExhausted,
            onBytes = accountBytes,
            onByteLimit = onByteLimit,
            diagnostics = diagnostics,
            onWebSocketUpgrade = {
                val tunnel = ProxyTunnelRelay(
                    client = client,
                    clientInput = clientInput,
                    upstream = upstream,
                    relayExecutor = relayPool,
                    flowSchedulers = flowSchedulers,
                    reserveBytes = reserveBytes,
                    limitExhausted = limitExhausted,
                    onBytes = accountBytes,
                    onByteLimit = onByteLimit,
                    onComplete = {
                        onHttpRequestComplete(flow, client, upstream, client.inetAddress, false)
                    },
                    onTerminal = { terminal -> diagnostics.record(terminal.diagnosticCategory) },
                    onUpstreamFailure = { reason ->
                        if (isTrafficAllowed()) recordFailure("${request.host}:${request.port}", reason)
                    },
                )
                when (tunnel.reserve()) {
                    ProxyTunnelRelayReservation.REJECTED -> false
                    ProxyTunnelRelayReservation.RESERVED -> {
                        if (tunnel.commit()) {
                            true
                        } else {
                            tunnel.abortBeforeCommit()
                            false
                        }
                    }
                }
            },
            onComplete = { onHttpRequestComplete(flow, client, upstream, client.inetAddress, false) },
        ).start()
        return true
    }

    private fun forwardPlainHttpRequest(
        bytes: ByteArray,
        upstream: Socket,
        flow: ProxyFlow,
        accountBytes: (Boolean, Int) -> Unit,
    ): Boolean {
        if (!isTrafficAllowed() || !isPlainHttpForwardingEnabled()) return false
        val reserved = reserveBytes(bytes.size)
        if (reserved < bytes.size) {
            onByteLimit()
            return false
        }
        if (!isTrafficAllowed() || !isPlainHttpForwardingEnabled()) return false
        val output = upstream.getOutputStream()
        var offset = 0
        while (offset < bytes.size) {
            if (!isTrafficAllowed() || !isPlainHttpForwardingEnabled()) return false
            val length = minOf(RESPONSE_BUFFER_SIZE, bytes.size - offset)
            if (!flowSchedulers.writeToInternet(flow, output, bytes, offset, length)) return false
            accountBytes(true, length)
            offset += length
        }
        if (limitExhausted()) {
            onByteLimit()
            return false
        }
        return true
    }

    private fun connectToDestination(destinations: List<InetAddress>, port: Int): AddressDialResult =
        addressDialer.connect(
            candidates = destinations,
            port = port,
            timeoutMillis = CONNECT_TIMEOUT_MILLIS,
            isCancelled = { isClosed() || !isTrafficAllowed() },
            registerSocket = registerSocket,
            releaseSocket = releaseOutboundSocket,
        )

    private fun createTunnelRelay(
        client: Socket,
        clientInput: BufferedInputStream,
        outbound: Socket,
        destination: String,
        authority: String,
        peerAddress: InetAddress,
    ): ProxyTunnelRelay = ProxyTunnelRelay(
        client = client,
        clientInput = clientInput,
        upstream = outbound,
        relayExecutor = relayPool,
        flowSchedulers = flowSchedulers,
        reserveBytes = reserveBytes,
        limitExhausted = limitExhausted,
        onBytes = byteAccountant(destination),
        onByteLimit = onByteLimit,
        onComplete = { onTunnelComplete(client, outbound, peerAddress) },
        onTerminal = { terminal -> diagnostics.record(terminal.diagnosticCategory) },
        onUpstreamFailure = { reason ->
            if (isTrafficAllowed()) recordFailure(authority, reason)
        },
    )

    private fun byteAccountant(destination: String): (Boolean, Int) -> Unit = { toInternet, count ->
        onBytes(toInternet, count)
        onGuestBytes(guestAddress, destination, count)
    }

    private fun recordFailure(destination: String, reason: String) {
        onFailedRequest(guestAddress, destination, reason)
    }

    private fun respond(
        socket: Socket,
        status: Int,
        phrase: String,
        message: String,
    ) {
        runCatching {
            val body = message.toByteArray(Charsets.UTF_8)
            val headers = buildString {
                append("HTTP/1.1 ").append(status).append(' ').append(phrase).append("\r\n")
                append("Connection: close\r\n")
                append("Content-Type: text/plain; charset=utf-8\r\n")
                append("Content-Length: ").append(body.size).append("\r\n")
                append("\r\n")
            }.toByteArray(Charsets.US_ASCII)
            socket.getOutputStream().apply {
                write(headers)
                write(body)
                flush()
            }
        }
    }

    private fun reason(status: Int): String = when (status) {
        400 -> "Bad Request"
        405 -> "Method Not Allowed"
        else -> "Bad Request"
    }

    private fun reasonBody(status: Int): String = when (status) {
        405 -> "Only HTTP CONNECT is supported."
        else -> "The CONNECT request is invalid."
    }

    private companion object {
        const val HEADER_TIMEOUT_MILLIS = 10_000
        const val CONNECT_TIMEOUT_MILLIS = 10_000
        val ALLOWED_CONNECT_PORTS = setOf(
            80, 443, 465, 587, 993, 995, 3478, 5060, 5222, 5223, 5228, 5349, 8080, 8443, 8883,
        )
        const val SOCKET_READ_TIMEOUT_MILLIS = 30_000
        const val RESPONSE_BUFFER_SIZE = 8 * 1024
        val CONNECT_ESTABLISHED = "HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII)
    }
}
