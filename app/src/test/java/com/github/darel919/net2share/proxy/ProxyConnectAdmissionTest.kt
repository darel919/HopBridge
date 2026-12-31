package com.github.darel919.net2share.proxy

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyConnectAdmissionTest {
    @Test
    fun secondRelayRejectionReturnsOneUnavailableResponseAndReleasesOwnership() {
        val upstreamServer = upstreamServer()
        val clientPair = socketPair()
        val relayPool = RejectSecondRelayExecutor()
        val diagnostics = ProxyDiagnostics()
        val clientCompletions = AtomicInteger()
        val outboundReleases = AtomicInteger()
        val tunnelStarts = AtomicInteger()
        val tunnelCompletions = AtomicInteger()
        val clientComplete = CountDownLatch(1)
        val handlerResources = requestHandler(
            client = clientPair.server,
            upstreamPort = upstreamServer.localPort,
            relayPool = relayPool,
            diagnostics = diagnostics,
            onOutboundReleased = {
                outboundReleases.incrementAndGet()
                it.close()
            },
            onClientComplete = {
                clientCompletions.incrementAndGet()
                it.close()
                clientComplete.countDown()
            },
            onTunnelStarted = { tunnelStarts.incrementAndGet() },
            onTunnelComplete = { _, _, _ -> tunnelCompletions.incrementAndGet() },
        )
        val handlerThread = Thread(handlerResources.handler::handle).apply { start() }

        try {
            clientPair.peer.getOutputStream().apply {
                write(connectRequest())
                flush()
            }
            upstreamServer.accept().use { upstreamPeer ->
                upstreamPeer.soTimeout = 2_000
                val response = clientPair.peer.getInputStream().readBytes().toString(Charsets.US_ASCII)
                assertEquals(1, response.windowed("HTTP/1.1".length).count { it == "HTTP/1.1" })
                assertTrue(response.startsWith("HTTP/1.1 503 Service Unavailable"))
                assertFalse(response.contains("200 Connection Established"))
                assertEquals(-1, upstreamPeer.getInputStream().read())
            }
            assertTrue(clientComplete.await(2, TimeUnit.SECONDS))
            handlerThread.join(2_000)
            relayPool.shutdown()
            assertTrue(relayPool.awaitTermination(2, TimeUnit.SECONDS))
            assertEquals(1, clientCompletions.get())
            assertEquals(1, outboundReleases.get())
            assertEquals(0, tunnelStarts.get())
            assertEquals(0, tunnelCompletions.get())
            assertEquals(1L, diagnostics.snapshot().counts["relay_capacity_rejected"])
        } finally {
            clientPair.close()
            upstreamServer.close()
            relayPool.shutdownNow()
            handlerResources.dnsPool.shutdownNow()
            handlerThread.join(2_000)
        }
    }

    @Test
    fun connectPreservesCoalescedPayloadAndDrainsResponseBeforeUpstreamReset() {
        val upstreamServer = upstreamServer()
        val clientPair = socketPair()
        val relayPool = relayPool()
        val diagnostics = ProxyDiagnostics()
        val tunnelCompleted = CountDownLatch(1)
        val handlerResources = requestHandler(
            client = clientPair.server,
            upstreamPort = upstreamServer.localPort,
            relayPool = relayPool,
            diagnostics = diagnostics,
            onTunnelComplete = { client, upstream, _ ->
                client.close()
                upstream.close()
                tunnelCompleted.countDown()
            },
        )
        val handlerThread = Thread(handlerResources.handler::handle).apply { start() }

        try {
            val guestOutput = clientPair.peer.getOutputStream()
            guestOutput.write(connectRequest() + "client-payload".toByteArray())
            guestOutput.flush()
            clientPair.peer.shutdownOutput()

            upstreamServer.accept().use { upstreamPeer ->
                upstreamPeer.soTimeout = 2_000
                assertEquals("client-payload", upstreamPeer.getInputStream().readBytes().toString(Charsets.US_ASCII))
                val clientInput = clientPair.peer.getInputStream()
                clientPair.peer.soTimeout = 2_000
                assertTrue(readHeader(clientInput).startsWith("HTTP/1.1 200 Connection Established"))
                upstreamPeer.getOutputStream().apply {
                    write("upstream-reply".toByteArray())
                    flush()
                }
                assertEquals("upstream-reply", readExactly(clientInput, "upstream-reply".length))
                upstreamPeer.setSoLinger(true, 0)
            }
            runCatching { clientPair.peer.getInputStream().readBytes() }
            assertTrue(tunnelCompleted.await(2, TimeUnit.SECONDS))
            handlerThread.join(2_000)
            assertEquals(1L, diagnostics.snapshot().counts["tunnel_upstream_reset"])
            assertEquals(1L, terminalCount(diagnostics))
        } finally {
            clientPair.close()
            upstreamServer.close()
            relayPool.shutdownNow()
            handlerResources.dnsPool.shutdownNow()
            handlerThread.join(2_000)
        }
    }

    private fun requestHandler(
        client: Socket,
        upstreamPort: Int,
        relayPool: ThreadPoolExecutor,
        diagnostics: ProxyDiagnostics,
        onOutboundReleased: (Socket) -> Unit = { it.close() },
        onClientComplete: (Socket) -> Unit = { it.close() },
        onTunnelStarted: () -> Unit = {},
        onTunnelComplete: (Socket, Socket, InetAddress) -> Unit = { guest, upstream, _ ->
            guest.close()
            upstream.close()
        },
    ): HandlerResources {
        val dnsPool = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(4))
        return HandlerResources(
            handler = ProxyRequestHandler(
                client = client,
                outboundNetwork = LocalOutboundNetwork(upstreamPort),
                localAddresses = emptySet(),
                access = PeerAccessController(false),
                diagnostics = diagnostics,
                onEvent = {},
                isClosed = { false },
                isTrafficAllowed = { true },
                isPlainHttpForwardingEnabled = { false },
                flowSchedulers = ProxyFlowSchedulers(16),
                dnsPool = dnsPool,
                relayPool = relayPool,
                registerSocket = { true },
                releaseOutboundSocket = onOutboundReleased,
                reserveBytes = { it },
                limitExhausted = { false },
                onBytes = { _, _ -> },
                onGuestBytes = { _, _, _ -> },
                onFailedRequest = { _, _, _ -> },
                onByteLimit = {},
                onClientComplete = onClientComplete,
                onTunnelStarted = onTunnelStarted,
                onTunnelComplete = onTunnelComplete,
                onHttpRequestStarted = { _, _, _ -> false },
                onHttpRequestComplete = { _, _, _, _, _ -> },
            ),
            dnsPool = dnsPool,
        )
    }

    private fun relayPool(): ThreadPoolExecutor = ThreadPoolExecutor(
        0,
        8,
        30,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        daemonThreadFactory(),
        ThreadPoolExecutor.AbortPolicy(),
    )

    private fun upstreamServer(): ServerSocket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply {
        soTimeout = 2_000
    }

    private fun socketPair(): SocketPair {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            val peer = Socket("127.0.0.1", listener.localPort)
            return SocketPair(listener.accept(), peer)
        }
    }

    private fun readHeader(input: java.io.InputStream): String {
        val output = ByteArrayOutputStream()
        val delimiter = byteArrayOf(13, 10, 13, 10)
        var matched = 0
        while (matched < delimiter.size) {
            val next = input.read()
            if (next < 0) break
            output.write(next)
            matched = if (next.toByte() == delimiter[matched]) matched + 1 else if (next.toByte() == delimiter[0]) 1 else 0
        }
        return output.toByteArray().toString(Charsets.US_ASCII)
    }

    private fun connectRequest(): ByteArray =
        "CONNECT example.com:443 HTTP/1.1\r\n\r\n".toByteArray(Charsets.US_ASCII)

    private fun terminalCount(diagnostics: ProxyDiagnostics): Long =
        diagnostics.snapshot().counts.filterKeys { it.startsWith("tunnel_") }.values.sumOf { it }

    private fun readExactly(input: java.io.InputStream, length: Int): String {
        val bytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(bytes, offset, length - offset)
            if (count < 0) break
            offset += count
        }
        return bytes.copyOf(offset).toString(Charsets.US_ASCII)
    }

    private fun daemonThreadFactory(): ThreadFactory = ThreadFactory { task ->
        Thread(task, "proxy-connect-test").apply { isDaemon = true }
    }

    private data class HandlerResources(
        val handler: ProxyRequestHandler,
        val dnsPool: ThreadPoolExecutor,
    )

    private data class SocketPair(val server: Socket, val peer: Socket) : AutoCloseable {
        override fun close() {
            server.close()
            peer.close()
        }
    }

    private class LocalOutboundNetwork(private val upstreamPort: Int) : OutboundNetwork {
        override fun resolve(host: String): List<InetAddress> = listOf(InetAddress.getByName("8.8.8.8"))

        override fun connect(
            address: InetAddress,
            port: Int,
            timeoutMillis: Int,
            onSocketCreated: (Socket) -> Boolean,
        ): Socket {
            val socket = Socket()
            if (!onSocketCreated(socket)) {
                socket.close()
                throw SocketException("Proxy session ended")
            }
            socket.connect(InetSocketAddress("127.0.0.1", upstreamPort), timeoutMillis)
            return socket
        }
    }

    private class RejectSecondRelayExecutor : ThreadPoolExecutor(
        0,
        2,
        30,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        ThreadFactory { task -> Thread(task, "proxy-connect-test-rejecting").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    ) {
        private val submissions = AtomicInteger()

        override fun execute(command: Runnable) {
            if (submissions.incrementAndGet() == 3) throw RejectedExecutionException()
            super.execute(command)
        }
    }
}
