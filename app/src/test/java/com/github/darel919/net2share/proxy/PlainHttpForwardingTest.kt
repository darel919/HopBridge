package com.github.darel919.net2share.proxy

import com.github.darel919.net2share.hotspot.HotspotInterfaceBinding
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlainHttpForwardingTest {
    @Test
    fun parsesOnlySafeAbsoluteFormGetAndHeadRequests() {
        val credential = Base64.getEncoder().encodeToString("net2share:session-token".toByteArray())
        val parsed = PlainHttpRequestParser.parse(
            ("GET http://Example.com/resource?q=1 HTTP/1.1\r\n" +
                "Host: example.com:80\r\n" +
                "Proxy-Authorization: Basic $credential\r\n" +
                "Accept: text/html\r\n" +
                "User-Agent: browser\r\n" +
                "Authorization: Bearer origin-secret\r\n" +
                "Cookie: session=private\r\n" +
                "X-Forwarded-For: 192.0.2.9\r\n" +
                "Connection: keep-alive\r\n\r\n").toByteArray(Charsets.US_ASCII),
        ) as PlainHttpParseResult.Valid
        val head = PlainHttpRequestParser.parse(
            "HEAD http://example.com HTTP/1.0\r\n\r\n".toByteArray(Charsets.US_ASCII),
        ) as PlainHttpParseResult.Valid
        val forwarded = parsed.request.toUpstreamBytes().toString(Charsets.US_ASCII)

        assertEquals("GET", parsed.request.method)
        assertEquals("/resource?q=1", parsed.request.target)
        assertEquals(80, parsed.request.port)
        assertEquals("session-token", parsed.request.credential)
        assertEquals(listOf("accept"), parsed.request.headers.map { it.first })
        assertEquals("HEAD", head.request.method)
        assertFalse(forwarded.contains("Proxy-Authorization"))
        assertFalse(forwarded.contains("origin-secret"))
        assertFalse(forwarded.contains("Cookie"))
        assertFalse(forwarded.contains("User-Agent"))
        assertFalse(forwarded.contains("X-Forwarded-For"))
        assertTrue(forwarded.contains("Connection: close\r\n"))
    }

    @Test
    fun rejectsBodiesUpgradesPrivatePortAndHostMismatch() {
        val requests = listOf(
            "GET http://example.com:8080/ HTTP/1.1\r\nHost: example.com:8080\r\n\r\n",
            "GET http://example.com/ HTTP/1.1\r\nHost: example.com\r\nContent-Length: 1\r\n\r\n",
            "GET http://example.com/ HTTP/1.1\r\nHost: example.com\r\nTransfer-Encoding: chunked\r\n\r\n",
            "GET http://example.com/ HTTP/1.1\r\nHost: example.com\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\n",
            "GET http://example.com/ HTTP/1.1\r\nHost: another.example\r\n\r\n",
            "GET http://example.com/%2 HTTP/1.1\r\nHost: example.com\r\n\r\n",
        )

        val bodyless = "GET http://example.com/ HTTP/1.1\r\nHost: example.com\r\nContent-Length: 0\r\n\r\n"
        assertTrue(PlainHttpRequestParser.parse(bodyless.toByteArray(Charsets.US_ASCII)) is PlainHttpParseResult.Valid)
        requests.forEach { request ->
            assertTrue(PlainHttpRequestParser.parse(request.toByteArray(Charsets.US_ASCII)) is PlainHttpParseResult.Rejected)
        }
        assertFalse(PlainHttpResponsePolicy.accepts("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n\r\n".toByteArray()))
        assertFalse(PlainHttpResponsePolicy.accepts("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray()))
    }

    @Test
    fun forwardingIsDisabledByDefaultAndApprovedHttpRequestsDoNotLeakCredentials() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { origin ->
            origin.soTimeout = 2_000
            val network = LocalServerOutboundNetwork(origin.localPort, listOf(InetAddress.getByName("8.8.8.8")))
            val binding = binding()
            val defaultProxy = proxy(binding, network)
            val defaultPort = defaultProxy.start()
            try {
                val disabledResponse = send(defaultPort, request())
                assertTrue(disabledResponse.startsWith("HTTP/1.1 405"))
                assertTrue(network.connectionPorts.isEmpty())
            } finally {
                defaultProxy.close()
            }

            val enabledProxy = proxy(binding, network, plainHttpForwardingEnabled = true)
            val proxyPort = enabledProxy.start()
            try {
                val pendingResponse = send(proxyPort, request())
                assertTrue(pendingResponse.startsWith("HTTP/1.1 503"))
                assertTrue(enabledProxy.approvePendingPeer())

                val client = Socket("127.0.0.1", proxyPort).apply { soTimeout = 2_000 }
                client.getOutputStream().apply {
                    write(request().toByteArray(Charsets.US_ASCII))
                    flush()
                }
                val upstream = origin.accept().apply { soTimeout = 2_000 }
                val reader = upstream.getInputStream().bufferedReader(Charsets.US_ASCII)
                val forwardedRequest = buildString {
                    while (true) {
                        val line = reader.readLine() ?: break
                        append(line).append('\n')
                        if (line.isEmpty()) break
                    }
                }
                upstream.getOutputStream().apply {
                    write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray(Charsets.US_ASCII))
                    flush()
                }
                upstream.close()
                val response = client.getInputStream().readBytes().toString(Charsets.US_ASCII)
                client.close()

                assertTrue(forwardedRequest.startsWith("GET /public?q=1 HTTP/1.1\n"))
                assertTrue(forwardedRequest.contains("Host: example.com\n"))
                assertTrue(forwardedRequest.contains("accept: text/html,*/*\n"))
                assertFalse(forwardedRequest.contains("Proxy-Authorization"))
                assertFalse(forwardedRequest.contains("origin-secret"))
                assertFalse(forwardedRequest.contains("Cookie"))
                assertFalse(forwardedRequest.contains("User-Agent"))
                assertFalse(forwardedRequest.contains("X-Forwarded-For"))
                assertTrue(response.endsWith("\r\n\r\nok"))
                assertEquals(listOf(80), network.connectionPorts.toList())
                assertFalse(enabledProxy.snapshot().access.peerApproved)
                assertTrue(send(proxyPort, request()).startsWith("HTTP/1.1 503"))
                assertTrue(enabledProxy.snapshot().access.approvalPending)
            } finally {
                enabledProxy.close()
            }
        }
    }

    @Test
    fun rejectsPrivateDestinationsBeforeConnecting() {
        val network = LocalServerOutboundNetwork(1, listOf(InetAddress.getByName("192.168.1.4")))
        val binding = binding()
        val proxy = proxy(binding, network, plainHttpForwardingEnabled = true)
        val port = proxy.start()
        try {
            assertTrue(send(port, request()).startsWith("HTTP/1.1 503"))
            assertTrue(proxy.approvePendingPeer())
            assertTrue(send(port, request()).startsWith("HTTP/1.1 403"))
            assertTrue(network.connectionPorts.isEmpty())
        } finally {
            proxy.close()
        }
    }

    private fun request(): String {
        val credential = Base64.getEncoder().encodeToString("net2share:session-token".toByteArray())
        return "GET http://example.com/public?q=1 HTTP/1.1\r\n" +
            "Host: example.com\r\n" +
            "Proxy-Authorization: Basic $credential\r\n" +
            "Accept: text/html,*/*\r\n" +
            "User-Agent: guest-browser\r\n" +
            "Authorization: Bearer origin-secret\r\n" +
            "Cookie: session=private\r\n" +
            "X-Forwarded-For: 192.0.2.9\r\n\r\n"
    }

    private fun send(port: Int, request: String): String = Socket("127.0.0.1", port).use { client ->
        client.soTimeout = 2_000
        client.getOutputStream().apply {
            write(request.toByteArray(Charsets.US_ASCII))
            flush()
        }
        client.getInputStream().readBytes().toString(Charsets.US_ASCII)
    }

    private fun proxy(
        binding: HotspotInterfaceBinding,
        network: OutboundNetwork,
        plainHttpForwardingEnabled: Boolean = false,
    ): HttpConnectProxy = HttpConnectProxy(
        binding = binding,
        localAddresses = setOf(binding.address),
        outboundNetwork = network,
        sessionToken = "session-token",
        diagnostics = ProxyDiagnostics(),
        onEvent = {},
        preferredPort = 0,
        plainHttpForwardingEnabled = plainHttpForwardingEnabled,
    )

    private fun binding(): HotspotInterfaceBinding =
        HotspotInterfaceBinding(InetAddress.getByName("127.0.0.1") as Inet4Address, 8, 1)

    private class LocalServerOutboundNetwork(
        private val serverPort: Int,
        private val resolvedAddresses: List<InetAddress>,
    ) : OutboundNetwork {
        val connectionPorts = CopyOnWriteArrayList<Int>()

        override fun resolve(host: String): List<InetAddress> = resolvedAddresses

        override fun connect(
            address: InetAddress,
            port: Int,
            timeoutMillis: Int,
            onSocketCreated: (Socket) -> Boolean,
        ): Socket {
            connectionPorts += port
            val socket = Socket()
            if (!onSocketCreated(socket)) {
                socket.close()
                throw SocketException("Proxy session ended")
            }
            socket.connect(InetSocketAddress("127.0.0.1", serverPort), timeoutMillis)
            return socket
        }
    }
}
