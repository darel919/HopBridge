package com.github.darel919.net2share.proxy

import com.github.darel919.net2share.hotspot.HotspotInterfaceBinding
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyCancellationTest {
    @Test
    fun earlyUnavailableRequestDoesNotStopAcceptingAfterTrafficIsEnabled() {
        val binding = HotspotInterfaceBinding(InetAddress.getByName("127.0.0.1") as Inet4Address, 8, 1)
        val proxy = HttpConnectProxy(
            binding = binding,
            localAddresses = setOf(binding.address),
            outboundNetwork = UnusedOutboundNetwork,
            sessionToken = "session-token",
            diagnostics = ProxyDiagnostics(),
            onEvent = {},
            preferredPort = 0,
            requireVerification = true,
        )
        val port = proxy.start()
        val credential = java.util.Base64.getEncoder().encodeToString("net2share:session-token".toByteArray())
        try {
            val unavailable = Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 1_000
                client.getOutputStream().write("GET / HTTP/1.1\r\n\r\n".toByteArray())
                client.getInputStream().bufferedReader().readLine()
            }
            assertTrue(unavailable.startsWith("HTTP/1.1 503"))

            proxy.setTrafficEnabled(true)
            val missingCredential = Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 1_000
                client.getOutputStream().write("CONNECT example.com:443 HTTP/1.1\r\n\r\n".toByteArray())
                client.getInputStream().readBytes().toString(Charsets.US_ASCII)
            }
            val approvalRequired = Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 1_000
                client.getOutputStream().write(connectRequest(credential))
                client.getOutputStream().flush()
                client.getInputStream().readBytes().toString(Charsets.US_ASCII)
            }

            assertTrue(missingCredential.startsWith("HTTP/1.1 407"))
            assertTrue(missingCredential.contains("Proxy-Authenticate: Basic realm=\"net2share\""))
            assertTrue(approvalRequired.startsWith("HTTP/1.1 503"))
            assertFalse(approvalRequired.contains("Proxy-Authenticate:"))
            assertTrue(proxy.snapshot().access.approvalPending)
        } finally {
            proxy.close()
        }
    }

    @Test
    fun repeatedInvalidCredentialsReturnRetryAfterWithoutCreatingApproval() {
        val binding = HotspotInterfaceBinding(InetAddress.getByName("127.0.0.1") as Inet4Address, 8, 1)
        val proxy = proxy(binding, UnusedOutboundNetwork)
        val port = proxy.start()
        val invalidCredential = java.util.Base64.getEncoder().encodeToString("net2share:wrong".toByteArray())
        try {
            val responses = (1..5).map {
                Socket("127.0.0.1", port).use { client ->
                    client.soTimeout = 1_000
                    client.getOutputStream().write(connectRequest(invalidCredential))
                    client.getOutputStream().flush()
                    client.getInputStream().readBytes().toString(Charsets.US_ASCII)
                }
            }

            assertTrue(responses.take(4).all { it.startsWith("HTTP/1.1 407") })
            assertTrue(responses.last().startsWith("HTTP/1.1 429"))
            assertTrue(responses.last().contains("Retry-After: 30"))
            assertFalse(proxy.snapshot().access.approvalPending)
            assertFalse(proxy.snapshot().access.peerApproved)
        } finally {
            proxy.close()
        }
    }

    @Test
    fun stoppingForwardingCancelsPartialRequestAndListener() {
        val binding = HotspotInterfaceBinding(InetAddress.getByName("127.0.0.1") as Inet4Address, 8, 1)
        val proxy = proxy(binding, UnusedOutboundNetwork)
        val port = proxy.start()
        val client = Socket()
        try {
            client.soTimeout = 1_500
            client.connect(InetSocketAddress("127.0.0.1", port), 1_000)
            client.getOutputStream().write("CONNECT ".toByteArray())
            client.getOutputStream().flush()

            proxy.stopForwarding()

            val result = try {
                client.getInputStream().read()
            } catch (failure: SocketException) {
                -1
            }
            assertTrue(result == -1)
            assertFalse(proxy.snapshot().trafficEnabled)
            assertFalse(proxy.isListenerReady())
        } finally {
            client.close()
            proxy.close()
        }
    }

    @Test
    fun closingProxyClosesAnOutboundSocketWhileConnecting() {
        val binding = HotspotInterfaceBinding(InetAddress.getByName("127.0.0.1") as Inet4Address, 8, 1)
        val outbound = BlockingOutboundNetwork()
        val proxy = proxy(binding, outbound)
        val port = proxy.start()
        val credential = java.util.Base64.getEncoder().encodeToString("net2share:session-token".toByteArray())
        val client = Socket()
        try {
            Socket("127.0.0.1", port).use { firstPeer ->
                firstPeer.soTimeout = 1_500
                firstPeer.getOutputStream().write(connectRequest(credential))
                assertTrue(firstPeer.getInputStream().bufferedReader().readLine().startsWith("HTTP/1.1 503"))
            }
            assertTrue(proxy.approvePendingPeer())
            client.soTimeout = 1_500
            client.connect(InetSocketAddress("127.0.0.1", port), 1_000)
            client.getOutputStream().write(connectRequest(credential))
            client.getOutputStream().flush()

            assertTrue(outbound.socketCreated.await(2, TimeUnit.SECONDS))
            proxy.close()

            assertTrue(outbound.createdSocket.get()?.isClosed == true)
            val result = runCatching { client.getInputStream().read() }.getOrNull()
            assertTrue(result == null || result == -1)
        } finally {
            client.close()
            proxy.close()
        }
    }

    private fun proxy(binding: HotspotInterfaceBinding, outbound: OutboundNetwork): HttpConnectProxy = HttpConnectProxy(
        binding = binding,
        localAddresses = setOf(binding.address),
        outboundNetwork = outbound,
        sessionToken = "session-token",
        diagnostics = ProxyDiagnostics(),
        onEvent = {},
        preferredPort = 0,
    )

    private fun connectRequest(credential: String): ByteArray =
        "CONNECT example.com:443 HTTP/1.1\r\nProxy-Authorization: Basic $credential\r\n\r\n".toByteArray()

    private object UnusedOutboundNetwork : OutboundNetwork {
        override fun resolve(host: String): List<InetAddress> = emptyList()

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
            return socket
        }
    }

    private class BlockingOutboundNetwork : OutboundNetwork {
        val socketCreated = CountDownLatch(1)
        val createdSocket = AtomicReference<Socket?>()

        override fun resolve(host: String): List<InetAddress> = listOf(InetAddress.getByName("8.8.8.8"))

        override fun connect(
            address: InetAddress,
            port: Int,
            timeoutMillis: Int,
            onSocketCreated: (Socket) -> Boolean,
        ): Socket {
            val socket = Socket()
            createdSocket.set(socket)
            if (!onSocketCreated(socket)) {
                socket.close()
                throw SocketException("Proxy session ended")
            }
            socketCreated.countDown()
            try {
                CountDownLatch(1).await(5, TimeUnit.SECONDS)
            } catch (failure: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (socket.isClosed) throw SocketException("Proxy session ended")
            return socket
        }
    }
}
