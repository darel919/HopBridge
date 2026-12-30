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
        val outbound = CountingOutboundNetwork()
        val proxy = HttpConnectProxy(
            binding = binding,
            localAddresses = setOf(binding.address),
            outboundNetwork = outbound,
            requireGuestApproval = true,
            diagnostics = ProxyDiagnostics(),
            onEvent = {},
            preferredPort = 0,
            requireVerification = true,
        )
        val port = proxy.start()
        try {
            val unavailable = Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 1_000
                client.getOutputStream().write("GET / HTTP/1.1\r\n\r\n".toByteArray())
                client.getInputStream().bufferedReader().readLine()
            }
            assertTrue(unavailable.startsWith("HTTP/1.1 503"))

            proxy.setTrafficEnabled(true)
            val approvalRequired = Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 1_000
                client.getOutputStream().write(connectRequest())
                client.getOutputStream().flush()
                client.getInputStream().readBytes().toString(Charsets.US_ASCII)
            }

            assertTrue(approvalRequired.startsWith("HTTP/1.1 503"))
            assertFalse(approvalRequired.contains("Proxy-Authenticate:"))
            assertTrue(proxy.snapshot().access.approvalPending)
            assertTrue(outbound.resolveCount == 0)
            assertTrue(outbound.connectCount == 0)
        } finally {
            proxy.close()
        }
    }

    @Test
    fun staleProxyAuthorizationDoesNotPreventManualApprovalOrReturn407() {
        val binding = HotspotInterfaceBinding(InetAddress.getByName("127.0.0.1") as Inet4Address, 8, 1)
        val proxy = proxy(binding, UnusedOutboundNetwork)
        val port = proxy.start()
        try {
            val response = Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 1_000
                client.getOutputStream().write(connectRequest())
                client.getOutputStream().flush()
                client.getInputStream().readBytes().toString(Charsets.US_ASCII)
            }

            assertTrue(response.startsWith("HTTP/1.1 503"))
            assertFalse(response.contains("407"))
            assertFalse(response.contains("Proxy-Authenticate:"))
            assertTrue(proxy.snapshot().access.approvalPending)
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
        val client = Socket()
        try {
            Socket("127.0.0.1", port).use { firstPeer ->
                firstPeer.soTimeout = 1_500
                firstPeer.getOutputStream().write(connectRequest())
                assertTrue(firstPeer.getInputStream().bufferedReader().readLine().startsWith("HTTP/1.1 503"))
            }
            assertTrue(proxy.approvePendingPeer())
            client.soTimeout = 1_500
            client.connect(InetSocketAddress("127.0.0.1", port), 1_000)
            client.getOutputStream().write(connectRequest())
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
        requireGuestApproval = true,
        diagnostics = ProxyDiagnostics(),
        onEvent = {},
        preferredPort = 0,
    )

    private fun connectRequest(): ByteArray =
        "CONNECT example.com:443 HTTP/1.1\r\nProxy-Authorization: Basic stale-saved-credential\r\n\r\n".toByteArray()

    private class CountingOutboundNetwork : OutboundNetwork {
        var resolveCount = 0
        var connectCount = 0

        override fun resolve(host: String): List<InetAddress> {
            resolveCount += 1
            return listOf(InetAddress.getByName("8.8.8.8"))
        }

        override fun connect(
            address: InetAddress,
            port: Int,
            timeoutMillis: Int,
            onSocketCreated: (Socket) -> Boolean,
        ): Socket {
            connectCount += 1
            val socket = Socket()
            if (!onSocketCreated(socket)) {
                socket.close()
                throw SocketException("Proxy session ended")
            }
            return socket
        }
    }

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
