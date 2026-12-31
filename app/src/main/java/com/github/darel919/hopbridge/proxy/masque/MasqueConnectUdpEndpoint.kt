package com.github.darel919.hopbridge.proxy.masque

import com.github.darel919.hopbridge.proxy.DestinationAddressPolicy
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

internal class MasqueConnectUdpEndpoint(
    private val generation: MasqueGeneration,
    private val identity: MasqueTlsIdentity,
    uriTemplate: String,
    private val route: MasqueRoute,
    private val approval: MasqueApprovalGate,
    private val limits: MasqueTrafficLimits,
    private val sessionQuota: MasqueSessionQuota? = null,
    maxSessions: Int = DEFAULT_MAX_SESSIONS,
) : AutoCloseable {
    private val template = requireNotNull(MasqueUriTemplate.parse(uriTemplate))
    private val closed = AtomicBoolean(false)
    private val sessionSlots = Semaphore(maxSessions)
    private val listeners = ConcurrentHashMap.newKeySet<SSLServerSocket>()
    private val connections = ConcurrentHashMap.newKeySet<Socket>()
    private val listenerLock = Any()

    init {
        require(maxSessions > 0)
        require(identity.authority == template.authority)
        require(route.generation == generation)
        require(approval.generation == generation)
        require(limits.generation == generation)
    }

    fun createListener(address: InetAddress, port: Int, backlog: Int): SSLServerSocket {
        check(!closed.get())
        val listener = identity.createServerSocket(address, port, backlog)
        synchronized(listenerLock) {
            if (closed.get()) {
                listener.close()
                throw IOException("The MASQUE endpoint is closed.")
            }
            listeners += listener
        }
        return listener
    }

    fun handle(connection: SSLSocket) {
        if (closed.get() || !connection.addToSet(connections)) return
        var tlsEstablished = false
        var permitAcquired = false
        try {
            if (connection.useClientMode) return
            connection.soTimeout = HANDSHAKE_TIMEOUT_MILLIS
            val acquired = if (sessionQuota == null) sessionSlots.tryAcquire() else sessionQuota.tryAcquire()
            if (!acquired) {
                writeError(connection, 503, "Service Unavailable")
                return
            }
            permitAcquired = true
            connection.startHandshake()
            tlsEstablished = true
            val applicationProtocol = runCatching { connection.handshakeApplicationProtocol }.getOrNull()
            if (!applicationProtocol.isNullOrEmpty() && applicationProtocol != HTTP_1_1_ALPN) return
            if (closed.get()) return
            serveEstablishedTlsConnection(connection)
        } catch (failure: SocketTimeoutException) {
            if (tlsEstablished && !connection.isClosed) writeError(connection, 408, "Request Timeout")
        } catch (failure: IOException) {
            Unit
        } catch (failure: RuntimeException) {
            if (tlsEstablished && !connection.isClosed) writeError(connection, 503, "Service Unavailable")
        } finally {
            if (permitAcquired) {
                if (sessionQuota == null) sessionSlots.release() else sessionQuota.release()
            }
            connections -= connection
            runCatching { connection.close() }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(listenerLock) {
            listeners.toList().forEach { listener -> runCatching { listener.close() } }
            listeners.clear()
        }
        connections.toList().forEach { connection -> runCatching { connection.close() } }
        connections.clear()
    }

    private fun serveEstablishedTlsConnection(connection: SSLSocket) {
        var routeStop: AutoCloseable? = null
        var trafficStop: AutoCloseable? = null
        var peerLease: MasquePeerLease? = null
        var datagram: MasqueConnectedDatagram? = null
        var upgraded = false
        try {
            routeStop = route.onInvalidated { runCatching { connection.close() } }
            trafficStop = limits.onTrafficStopped { runCatching { connection.close() } }
            if (!isCurrent()) {
                writeError(connection, 503, "Service Unavailable")
                return
            }
            connection.soTimeout = HEADER_TIMEOUT_MILLIS
            val header = MasqueHttp1RequestParser.readHeaderBlock(connection.getInputStream())
            if (header == null) {
                writeError(connection, 431, "Request Header Fields Too Large")
                return
            }
            val request = MasqueHttp1RequestParser.parse(header, identity.authority)
            if (request is MasqueHttpRequestParseResult.Rejected) {
                writeError(connection, request.status, reasonPhrase(request.status))
                return
            }
            when (val admission = approval.authorize(connection.inetAddress)) {
                is MasqueAdmission.Approved -> peerLease = admission.lease
                MasqueAdmission.Disabled -> {
                    writeError(connection, 503, "Service Unavailable")
                    return
                }
                MasqueAdmission.ApprovalPending, MasqueAdmission.PeerRejected -> {
                    writeError(connection, 403, "Forbidden")
                    return
                }
            }
            val lease = requireNotNull(peerLease)
            if (lease.generation != generation || !sameAddress(lease.peer, connection.inetAddress)) {
                writeError(connection, 403, "Forbidden")
                return
            }
            val revoke = lease.onRevoked { runCatching { connection.close() } }
            try {
                if (!lease.isActive()) {
                    writeError(connection, 403, "Forbidden")
                    return
                }
                val parsed = request as MasqueHttpRequestParseResult.Valid
                val target = template.extractTarget(parsed.requestTarget)
                if (target == null) {
                    writeError(connection, 400, "Bad Request")
                    return
                }
                val opened = openTarget(target)
                if (opened is OpenTargetResult.Rejected) {
                    writeError(connection, opened.status, reasonPhrase(opened.status))
                    return
                }
                datagram = (opened as OpenTargetResult.Opened).datagram
                if (!isAvailable(lease) || !matchesResolvedTarget(datagram!!.target, opened.target)) {
                    writeError(connection, 503, "Service Unavailable")
                    return
                }
                connection.soTimeout = 0
                upgraded = true
                connection.getOutputStream().apply {
                    write(SWITCHING_PROTOCOLS)
                    flush()
                }
                val session = MasqueCapsuleSession(
                    input = connection.getInputStream(),
                    output = connection.getOutputStream(),
                    closeConnection = { connection.close() },
                    datagram = requireNotNull(datagram),
                    route = route,
                    peerLease = lease,
                    limits = limits,
                    generation = generation,
                )
                datagram = null
                peerLease = null
                session.run()
            } finally {
                runCatching { revoke.close() }
            }
        } catch (failure: SocketTimeoutException) {
            if (!upgraded && !connection.isClosed) writeError(connection, 408, "Request Timeout")
        } catch (failure: IOException) {
            if (!upgraded && !connection.isClosed) writeError(connection, 502, "Bad Gateway")
        } finally {
            runCatching { datagram?.close() }
            runCatching { peerLease?.close() }
            runCatching { trafficStop?.close() }
            runCatching { routeStop?.close() }
        }
    }

    private fun openTarget(target: MasqueTargetAddress): OpenTargetResult {
        if (!isCurrent()) return OpenTargetResult.Rejected(503)
        val addresses = try {
            target.literalAddress?.let(::listOf) ?: route.resolve(target.host)
        } catch (failure: IOException) {
            return OpenTargetResult.Rejected(502)
        } catch (failure: RuntimeException) {
            return OpenTargetResult.Rejected(502)
        }
        val uniqueAddresses = addresses.distinctBy { it.address.toList() }
        if (uniqueAddresses.isEmpty()) return OpenTargetResult.Rejected(502)
        if (uniqueAddresses.size > MAX_DNS_RESULTS ||
            uniqueAddresses.any { !DestinationAddressPolicy.accepts(it, route.localAddresses) }
        ) return OpenTargetResult.Rejected(403)
        if (!isCurrent()) return OpenTargetResult.Rejected(503)
        val resolved = MasqueResolvedTarget(generation, target.host, uniqueAddresses.first(), target.port)
        val datagram = try {
            route.openConnectedDatagram(resolved)
        } catch (failure: IOException) {
            return OpenTargetResult.Rejected(502)
        } catch (failure: RuntimeException) {
            return OpenTargetResult.Rejected(502)
        }
        if (!matchesResolvedTarget(datagram.target, resolved) || !route.isCurrent()) {
            runCatching { datagram.close() }
            return OpenTargetResult.Rejected(502)
        }
        return OpenTargetResult.Opened(datagram, resolved)
    }

    private fun isAvailable(lease: MasquePeerLease): Boolean = isCurrent() &&
        runCatching { lease.isActive() && limits.isTrafficAllowed() }.getOrDefault(false)

    private fun isCurrent(): Boolean = !closed.get() && route.isCurrent() && limits.isTrafficAllowed()

    private fun matchesResolvedTarget(actual: MasqueResolvedTarget, expected: MasqueResolvedTarget): Boolean =
        actual.generation == expected.generation && actual.host == expected.host && actual.port == expected.port &&
            actual.address.address.contentEquals(expected.address.address)

    private fun writeError(connection: Socket, status: Int, reason: String) {
        runCatching {
            connection.getOutputStream().write(
                "HTTP/1.1 $status $reason\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"
                    .toByteArray(Charsets.US_ASCII),
            )
            connection.getOutputStream().flush()
        }
    }

    private fun reasonPhrase(status: Int): String = when (status) {
        400 -> "Bad Request"
        403 -> "Forbidden"
        405 -> "Method Not Allowed"
        408 -> "Request Timeout"
        431 -> "Request Header Fields Too Large"
        502 -> "Bad Gateway"
        else -> "Service Unavailable"
    }

    private fun sameAddress(left: InetAddress, right: InetAddress): Boolean =
        left.address.contentEquals(right.address)

    private fun Socket.addToSet(set: MutableSet<Socket>): Boolean {
        set += this
        if (closed.get()) {
            set -= this
            runCatching { close() }
            return false
        }
        return true
    }

    private sealed interface OpenTargetResult {
        data class Opened(
            val datagram: MasqueConnectedDatagram,
            val target: MasqueResolvedTarget,
        ) : OpenTargetResult
        data class Rejected(val status: Int) : OpenTargetResult
    }

    private companion object {
        const val DEFAULT_MAX_SESSIONS = 16
        const val MAX_DNS_RESULTS = 64
        const val HANDSHAKE_TIMEOUT_MILLIS = 10_000
        const val HEADER_TIMEOUT_MILLIS = 10_000
        const val HTTP_1_1_ALPN = "http/1.1"
        val SWITCHING_PROTOCOLS = (
            "HTTP/1.1 101 Switching Protocols\r\n" +
                "Connection: Upgrade\r\n" +
                "Upgrade: connect-udp\r\n" +
                "Capsule-Protocol: ?1\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)
    }
}
