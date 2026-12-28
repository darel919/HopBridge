package com.github.darel919.net2share.proxy

import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Future
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal class ProxyRequestHandler(
    private val client: Socket,
    private val outboundNetwork: OutboundNetwork,
    private val localAddresses: Set<InetAddress>,
    private val access: PeerAccessController,
    private val diagnostics: ProxyDiagnostics,
    private val onEvent: (ProxyEvent) -> Unit,
    private val isClosed: () -> Boolean,
    private val isTrafficAllowed: () -> Boolean,
    private val dnsPool: ThreadPoolExecutor,
    private val relayPool: ThreadPoolExecutor,
    private val registerSocket: (Socket) -> Boolean,
    private val releaseOutboundSocket: (Socket) -> Unit,
    private val reserveBytes: (Int) -> Int,
    private val limitExhausted: () -> Boolean,
    private val onBytes: (Boolean, Int) -> Unit,
    private val onByteLimit: () -> Unit,
    private val onClientComplete: (Socket) -> Unit,
    private val onTunnelStarted: () -> Unit,
    private val onTunnelComplete: (Socket, Socket, InetAddress) -> Unit,
) {
    fun handle() {
        var outbound: Socket? = null
        var tunnelStarted = false
        var authenticatedPeer = false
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
            when (val parsed = ConnectRequestParser.parse(headerBytes)) {
                is ConnectParseResult.Rejected -> {
                    diagnostics.record(parsed.category)
                    respond(client, parsed.status, reason(parsed.status), reasonBody(parsed.status), parsed.status == 407)
                    return
                }
                is ConnectParseResult.Valid -> {
                    val request = parsed.request
                    if (request.port != 443) {
                        diagnostics.record("destination_denied")
                        respond(client, 403, "Forbidden", "Only public HTTPS on port 443 is allowed.")
                        return
                    }
                    when (access.authorize(client.inetAddress, request.credential)) {
                        PeerAccessDecision.Denied -> {
                            diagnostics.record("peer_denied")
                            respond(client, 407, "Proxy Authentication Required", "Enter this session's proxy password.", true)
                            return
                        }
                        PeerAccessDecision.PendingApproval -> {
                            diagnostics.record("approval_required")
                            onEvent(ProxyEvent.AccessChanged)
                            respond(client, 503, "Service Unavailable", "Approve this device in net2share, then retry.")
                            return
                        }
                        PeerAccessDecision.Approved -> authenticatedPeer = true
                    }
                    val destinations = when (val resolution = resolveDestinations(request.host)) {
                        is DestinationResolution.Allowed -> resolution.addresses
                        DestinationResolution.Blocked -> {
                            diagnostics.record("destination_denied")
                            respond(client, 403, "Forbidden", "This destination is not allowed.")
                            return
                        }
                        DestinationResolution.TimedOut -> {
                            diagnostics.record("request_timeout")
                            respond(client, 504, "Gateway Timeout", "Destination lookup timed out.")
                            return
                        }
                        DestinationResolution.Failed -> {
                            diagnostics.record("upstream_failure")
                            respond(client, 502, "Bad Gateway", "Destination lookup failed.")
                            return
                        }
                    }
                    val connection = connectToDestination(destinations)
                    outbound = connection.socket
                    if (outbound == null) {
                        diagnostics.record("upstream_failure")
                        if (connection.timedOut) {
                            respond(client, 504, "Gateway Timeout", "The upstream connection timed out.")
                        } else {
                            respond(client, 502, "Bad Gateway", "The upstream connection failed.")
                        }
                        return
                    }
                    client.soTimeout = SOCKET_READ_TIMEOUT_MILLIS
                    outbound.soTimeout = SOCKET_READ_TIMEOUT_MILLIS
                    client.getOutputStream().write(CONNECT_ESTABLISHED)
                    client.getOutputStream().flush()
                    onTunnelStarted()
                    tunnelStarted = startTunnel(client, clientInput, outbound, client.inetAddress)
                    if (!tunnelStarted) {
                        diagnostics.record("relay_capacity_rejected")
                        respond(client, 503, "Service Unavailable", "The proxy is busy.")
                    }
                    outbound = null
                }
            }
        } catch (failure: SocketTimeoutException) {
            diagnostics.record("request_timeout")
            respond(client, 504, "Gateway Timeout", "The request timed out.")
        } catch (failure: IOException) {
            if (!isClosed()) diagnostics.record("connection_failure")
        } catch (failure: RuntimeException) {
            diagnostics.record("request_failure")
            respond(client, 502, "Bad Gateway", "The proxy could not complete the request.")
        } finally {
            outbound?.let(releaseOutboundSocket)
            if (authenticatedPeer && !tunnelStarted) {
                access.complete(client.inetAddress)
                onEvent(ProxyEvent.AccessChanged)
            }
            if (!tunnelStarted) onClientComplete(client)
        }
    }

    private fun resolveDestinations(host: String): DestinationResolution {
        val lookup: Future<List<InetAddress>> = runCatching {
            dnsPool.submit<List<InetAddress>> { outboundNetwork.resolve(host) }
        }.getOrElse { return DestinationResolution.Failed }
        val resolved = try {
            lookup.get(DNS_TIMEOUT_MILLIS.toLong(), TimeUnit.MILLISECONDS)
        } catch (failure: java.util.concurrent.TimeoutException) {
            lookup.cancel(true)
            dnsPool.purge()
            return DestinationResolution.TimedOut
        } catch (failure: Exception) {
            return DestinationResolution.Failed
        }
        if (resolved.isEmpty() || resolved.size > MAX_DNS_ADDRESSES ||
            resolved.any { !DestinationAddressPolicy.accepts(it, localAddresses) }
        ) {
            return DestinationResolution.Blocked
        }
        return DestinationResolution.Allowed(resolved.distinctBy { it.address.toList() })
    }

    private fun connectToDestination(destinations: List<InetAddress>): ConnectionResult {
        val deadline = System.nanoTime() + CONNECT_TIMEOUT_MILLIS * 1_000_000L
        destinations.forEach { address ->
            if (isClosed()) return ConnectionResult(null, false)
            val remainingNanos = deadline - System.nanoTime()
            if (remainingNanos <= 0L) return ConnectionResult(null, true)
            val timeoutMillis = ((remainingNanos + 999_999L) / 1_000_000L)
                .coerceAtMost(CONNECT_TIMEOUT_MILLIS.toLong())
                .toInt()
            var pendingSocket: Socket? = null
            try {
                val socket = outboundNetwork.connect(address, 443, timeoutMillis) { created ->
                    pendingSocket = created
                    registerSocket(created)
                }
                if (isClosed()) {
                    pendingSocket?.let(releaseOutboundSocket)
                    return ConnectionResult(null, false)
                }
                return ConnectionResult(socket, false)
            } catch (failure: SocketTimeoutException) {
                pendingSocket?.let(releaseOutboundSocket)
                return ConnectionResult(null, true)
            } catch (failure: IOException) {
                pendingSocket?.let(releaseOutboundSocket)
            } catch (failure: RuntimeException) {
                pendingSocket?.let(releaseOutboundSocket)
                return ConnectionResult(null, false)
            }
        }
        return ConnectionResult(null, false)
    }

    private fun startTunnel(
        client: Socket,
        clientInput: BufferedInputStream,
        outbound: Socket,
        peerAddress: InetAddress,
    ): Boolean {
        ProxyTunnelRelay(
            client = client,
            clientInput = clientInput,
            upstream = outbound,
            relayExecutor = relayPool,
            reserveBytes = reserveBytes,
            limitExhausted = limitExhausted,
            onBytes = onBytes,
            onByteLimit = onByteLimit,
            onComplete = { onTunnelComplete(client, outbound, peerAddress) },
        ).start()
        return true
    }

    private fun respond(
        socket: Socket,
        status: Int,
        phrase: String,
        message: String,
        authenticate: Boolean = false,
    ) {
        runCatching {
            val body = message.toByteArray(Charsets.UTF_8)
            val headers = buildString {
                append("HTTP/1.1 ").append(status).append(' ').append(phrase).append("\r\n")
                append("Connection: close\r\n")
                append("Content-Type: text/plain; charset=utf-8\r\n")
                append("Content-Length: ").append(body.size).append("\r\n")
                if (authenticate) append("Proxy-Authenticate: Basic realm=\"net2share\"\r\n")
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
        407 -> "Proxy Authentication Required"
        else -> "Bad Request"
    }

    private fun reasonBody(status: Int): String = when (status) {
        405 -> "Only HTTP CONNECT is supported."
        407 -> "Enter this session's proxy password."
        else -> "The CONNECT request is invalid."
    }

    private data class ConnectionResult(
        val socket: Socket?,
        val timedOut: Boolean,
    )

    private sealed interface DestinationResolution {
        data class Allowed(val addresses: List<InetAddress>) : DestinationResolution
        data object Blocked : DestinationResolution
        data object TimedOut : DestinationResolution
        data object Failed : DestinationResolution
    }

    private companion object {
        const val HEADER_TIMEOUT_MILLIS = 10_000
        const val CONNECT_TIMEOUT_MILLIS = 10_000
        const val DNS_TIMEOUT_MILLIS = 10_000
        const val MAX_DNS_ADDRESSES = 16
        const val SOCKET_READ_TIMEOUT_MILLIS = 30_000
        val CONNECT_ESTABLISHED = "HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII)
    }
}
