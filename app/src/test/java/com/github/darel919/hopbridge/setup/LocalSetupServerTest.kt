package com.github.darel919.hopbridge.setup

import com.github.darel919.hopbridge.hotspot.HotspotInterfaceBinding
import com.github.darel919.hopbridge.proxy.HttpConnectProxy
import com.github.darel919.hopbridge.proxy.OutboundNetwork
import com.github.darel919.hopbridge.proxy.ProxyDiagnostics
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalSetupServerTest {
    @Test
    fun servesPacAndHeadWithMatchingMetadataWithoutCountingHeadOrHealthChecks() {
        fixture().use { fixture ->
            val get = request(fixture.port, "GET /proxy.pac HTTP/1.1")
            val head = request(fixture.port, "HEAD /proxy.pac HTTP/1.1")
            val getBody = responseBody(get)

            assertTrue(get.startsWith("HTTP/1.1 200 OK"))
            assertTrue(get.contains("Content-Type: application/x-ns-proxy-autoconfig\r\n"))
            assertTrue(get.contains("Cache-Control: no-store\r\n"))
            assertEquals(getBody.toByteArray(Charsets.ISO_8859_1).size.toString(), header(get, "Content-Length"))
            assertTrue(head.startsWith("HTTP/1.1 200 OK"))
            assertEquals(header(get, "Content-Length"), header(head, "Content-Length"))
            assertEquals("", responseBody(head))
            assertEquals(1L, fixture.state.observations().pacResponseCount)
            assertEquals(0L, fixture.state.observations().instructionsOpenedCount)
        }
    }

    @Test
    fun validatesHostAndLimitsRoutesAndMethods() {
        fixture().use { fixture ->
            val unexpectedHost = request(fixture.port, "GET / HTTP/1.1", host = "other.example:${fixture.port}")
            val unsupportedMethod = request(fixture.port, "POST /proxy.pac HTTP/1.1")
            val unknownPath = request(fixture.port, "GET /files/secrets HTTP/1.1")

            assertTrue(unexpectedHost.startsWith("HTTP/1.1 421 Misdirected Request"))
            assertFalse(responseBody(unexpectedHost).contains("other.example"))
            assertTrue(unsupportedMethod.startsWith("HTTP/1.1 405 Method Not Allowed"))
            assertTrue(unsupportedMethod.contains("Allow: GET, HEAD\r\n"))
            assertTrue(unknownPath.startsWith("HTTP/1.1 404 Not Found"))
            assertEquals(0L, fixture.state.observations().instructionsOpenedCount)
            assertEquals(0L, fixture.state.observations().pacResponseCount)
        }
    }

    @Test
    fun fallsBackWhenPreferredSetupPortIsOccupied() {
        val binding = loopbackBinding()
        ServerSocket().use { blocker ->
            blocker.reuseAddress = false
            blocker.bind(InetSocketAddress(binding.address, 0), 1)
            val server = LocalSetupServer(binding, preferredPort = blocker.localPort)
            try {
                val port = server.bind()
                assertTrue(port.number in 1..65_535)
                assertFalse(port.number == blocker.localPort)
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun closeStopsTheListenerAndIsSafeToRepeat() {
        fixture(runHealthCheck = false).use { fixture ->
            assertTrue(fixture.server.isReady())
            fixture.server.close()
            fixture.server.close()
            val failure = runCatching { request(fixture.port, "GET / HTTP/1.1") }.exceptionOrNull()

            assertFalse(fixture.server.isReady())
            assertTrue(failure is IOException)
        }
    }

    @Test
    fun pauseAndDisableReturnUnavailableWithoutCountingPacReads() {
        fixture().use { fixture ->
            val ready = fixture.state.snapshot()
            fixture.state.update(ready.copy(proxyListenerReady = false, proxyTrafficReady = false))
            val guide = request(fixture.port, "GET / HTTP/1.1")
            val paused = request(fixture.port, "GET /proxy.pac HTTP/1.1")
            fixture.state.update(ready.copy(pacEnabled = false))
            val disabled = request(fixture.port, "GET /proxy.pac HTTP/1.1")

            assertTrue(guide.startsWith("HTTP/1.1 200 OK"))
            assertTrue(paused.startsWith("HTTP/1.1 503 Service Unavailable"))
            assertTrue(disabled.startsWith("HTTP/1.1 404 Not Found"))
            assertEquals(0L, fixture.state.observations().pacResponseCount)
        }
    }

    @Test
    fun resetsObservationsByGenerationAndIgnoresStaleRequests() {
        fixture().use { fixture ->
            request(fixture.port, "GET / HTTP/1.1")
            val previous = fixture.state.snapshot()
            fixture.state.update(previous.copy(generation = previous.generation + 1L))
            fixture.state.recordInstructionsOpened(previous.generation)
            val current = fixture.state.observations()

            assertEquals(previous.generation + 1L, current.generation)
            assertEquals(0L, current.instructionsOpenedCount)
            request(fixture.port, "GET /help HTTP/1.1")
            assertEquals(1L, fixture.state.observations().instructionsOpenedCount)
        }
    }

    @Test
    fun pageRendererReceivesSafeEndpointAndGuestApprovalMode() {
        val modelRef = AtomicReference<GuestSetupPageModel?>()
        fixture(renderer = GuestSetupPageRenderer { model, _ ->
            modelRef.set(model)
            "setup".toByteArray()
        }).use { fixture ->
            val response = request(
                fixture.port,
                "GET / HTTP/1.1",
                extraHeaders = "Accept-Language: id-ID,id;q=0.9\r\nUser-Agent: Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1\r\n",
            )
            val model = checkNotNull(modelRef.get())

            assertTrue(response.startsWith("HTTP/1.1 200 OK"))
            assertEquals("http://${fixture.binding.hostAddress}:${fixture.port}/proxy.pac", model.pacUrl)
            assertEquals(GuestSetupLanguage.Indonesian, model.language)
            assertEquals(GuestPlatform.Other, model.suggestedPlatform)
            assertFalse(model.requireGuestApproval)
            assertFalse(model.toString().contains("session-token"))
            assertEquals(1L, fixture.state.observations().instructionsOpenedCount)
        }
    }

    @Test
    fun guestPageUsesBilingualStaticMarkupWithoutProxyAuthentication() {
        fixture().use { fixture ->
            val response = request(
                fixture.port,
                "GET / HTTP/1.1",
                extraHeaders = "Accept-Language: id-ID\r\nUser-Agent: Mozilla/5.0 (Linux; Android 15; Pixel) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36\r\n",
            )
            val body = responseBody(response)

            assertTrue(response.startsWith("HTTP/1.1 200 OK"))
            assertTrue(response.contains("Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'"))
            assertTrue(body.contains("<html lang=\"id\">"))
            assertTrue(body.contains("Pengaturan otomatis"))
            assertTrue(body.contains("Persetujuan tamu tidak aktif"))
            assertTrue(body.contains("Kata sandi proxy tidak digunakan"))
            assertFalse(body.contains("HTTP 407"))
            assertFalse(body.contains("Proxy-Authenticate"))
            assertFalse(body.contains("PIN proxy"))
            assertTrue(body.contains("name=\"platform\""))
            assertTrue(body.contains("readonly"))
            assertFalse(body.contains("<script"))
            assertFalse(body.contains("session-token"))
        }
    }

    @Test
    fun guestPageExplainsManualApprovalOnlyWhenTheSessionRequiresIt() {
        fixture(requireGuestApproval = true).use { fixture ->
            val body = responseBody(request(fixture.port, "GET / HTTP/1.1"))

            assertTrue(body.contains("Guest approval is on for this session"))
            assertFalse(body.contains("Guest approval is off"))
            assertTrue(body.contains("does not verify a device name or MAC address"))
        }
    }

    @Test
    fun guestInstructionsDescribeAuthOffRecoveryAndConditionalApproval() {
        val copy = GuestSetupCopy.forLanguage(GuestSetupLanguage.English)
        val appleGuide = copy.guides.getValue(GuestPlatform.Apple).setup.joinToString(" ")

        assertTrue(copy.manualText.contains("Leave proxy authentication off"))
        assertTrue(copy.manualText.contains("clear any saved proxy username or password"))
        assertTrue(copy.approvalRequiredBody.contains("one guest network address at a time"))
        assertTrue(copy.approvalOffBody.contains("No proxy password is used"))
        assertTrue(appleGuide.contains("turn Authentication off"))
        assertTrue(appleGuide.contains("If guest approval is on"))
    }

    @Test
    fun reportsSuccessfulPageAndPacObservationsToTheHost() {
        val observedGenerations = mutableListOf<Long>()
        fixture(
            onObservation = { generation ->
                observedGenerations.add(generation)
                Unit
            },
        ).use { fixture ->
            request(fixture.port, "GET / HTTP/1.1")
            request(fixture.port, "GET /proxy.pac HTTP/1.1")

            assertEquals(listOf(1L, 1L), observedGenerations)
            assertEquals(1L, fixture.state.observations().instructionsOpenedCount)
            assertEquals(1L, fixture.state.observations().pacResponseCount)
        }
    }

    @Test
    fun pacReadDoesNotCreateOrApproveProxyPeer() {
        val binding = loopbackBinding()
        val proxy = HttpConnectProxy(
            binding = binding,
            localAddresses = setOf(binding.address),
            outboundNetwork = UnusedOutboundNetwork,
            requireGuestApproval = false,
            diagnostics = ProxyDiagnostics(),
            onEvent = {},
            preferredPort = 0,
        )
        val proxyPort = proxy.start()
        try {
            fixture(binding, proxyPort).use { fixture ->
                val response = request(fixture.port, "GET /proxy.pac HTTP/1.1")
                val access = proxy.snapshot().access

                assertTrue(response.startsWith("HTTP/1.1 200 OK"))
                assertFalse(access.approvalPending)
                assertFalse(access.peerApproved)
            }
        } finally {
            proxy.close()
        }
    }

    private fun fixture(
        renderer: GuestSetupPageRenderer = ExistingGuestSetupPageRenderer,
        onObservation: (Long) -> Unit = {},
        runHealthCheck: Boolean = true,
        requireGuestApproval: Boolean = false,
    ): Fixture = fixture(loopbackBinding(), 8080, renderer, onObservation, runHealthCheck, requireGuestApproval)

    private fun fixture(
        binding: HotspotInterfaceBinding,
        proxyPort: Int,
        renderer: GuestSetupPageRenderer = ExistingGuestSetupPageRenderer,
        onObservation: (Long) -> Unit = {},
        runHealthCheck: Boolean = true,
        requireGuestApproval: Boolean = false,
    ): Fixture {
        val server = LocalSetupServer(binding, renderer, preferredPort = 0, onObservation = onObservation)
        val setupPort = server.bind()
        val state = SetupSessionState(
            SetupSessionSnapshot(
                generation = 1L,
                setupEndpoint = SetupEndpoint(binding.address, setupPort),
                proxyEndpoint = ProxyEndpoint.from(binding, proxyPort),
                setupListenerReady = true,
                proxyListenerReady = true,
                proxyTrafficReady = true,
                approvalState = if (requireGuestApproval) SetupApprovalState.AwaitingRequest else SetupApprovalState.NotRequired,
                pacEnabled = true,
                requireGuestApproval = requireGuestApproval,
            ),
        ) { 100L }
        server.start(state)
        if (runHealthCheck) assertTrue(server.healthCheck())
        return Fixture(binding, setupPort.number, server, state)
    }

    private fun request(port: Int, line: String, host: String? = null, extraHeaders: String = ""): String {
        val binding = loopbackBinding()
        val authority = host ?: "${binding.hostAddress}:$port"
        return Socket().use { socket ->
            socket.soTimeout = 2_000
            socket.connect(InetSocketAddress(binding.address, port), 1_000)
            socket.getOutputStream().write("$line\r\nHost: $authority\r\n${extraHeaders}Connection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            socket.getOutputStream().flush()
            socket.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
        }
    }

    private fun header(response: String, name: String): String? =
        response.substringBefore("\r\n\r\n").lineSequence()
            .firstOrNull { it.startsWith("$name:", ignoreCase = true) }
            ?.substringAfter(':')
            ?.trim()

    private fun responseBody(response: String): String = response.substringAfter("\r\n\r\n", "")

    private fun loopbackBinding(): HotspotInterfaceBinding {
        val address = InetAddress.getByName("127.0.0.1") as Inet4Address
        val networkInterface = checkNotNull(NetworkInterface.getByInetAddress(address))
        val interfaceAddress = networkInterface.interfaceAddresses
            .first { it.address.address.contentEquals(address.address) }
        return HotspotInterfaceBinding(address, interfaceAddress.networkPrefixLength, networkInterface.index)
    }

    private data class Fixture(
        val binding: HotspotInterfaceBinding,
        val port: Int,
        val server: LocalSetupServer,
        val state: SetupSessionState,
    ) : AutoCloseable {
        override fun close() = server.close()
    }

    private object UnusedOutboundNetwork : OutboundNetwork {
        override fun resolve(host: String): List<InetAddress> = emptyList()

        override fun connect(
            address: InetAddress,
            port: Int,
            timeoutMillis: Int,
            onSocketCreated: (Socket) -> Boolean,
        ): Socket = throw IOException("Unused outbound connection")
    }
}
