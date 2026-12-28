package com.github.darel919.net2share.setup

import com.github.darel919.net2share.hotspot.HotspotInterfaceBinding
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class PacScriptTest {
    @Test
    fun exportsTheRenderedScriptForNodeBehaviorVerificationWhenRequested() {
        val outputPath = System.getProperty("net2share.pacFixture")
        assumeTrue(!outputPath.isNullOrBlank())
        val output = File(checkNotNull(outputPath))
        output.parentFile?.let { parent -> if (!parent.exists()) check(parent.mkdirs()) }
        output.writeBytes(PacScript.render(snapshot(binding("192.168.48.1"), generation = 1L)))
    }

    @Test
    fun rendersDeterministicStrictOriginRuleWithoutExternalDirectFallback() {
        val binding = binding("192.168.48.1")
        val first = snapshot(binding, generation = 1L)
        val second = snapshot(binding, generation = 2L)

        val script = PacScript.render(first).toString(Charsets.US_ASCII)

        assertEquals(PacScript.render(first).toList(), PacScript.render(second).toList())
        assertEquals(1, Regex("function FindProxyForURL").findAll(script).count())
        assertTrue(script.contains("authority === \"192.168.48.1:8081\""))
        assertTrue(script.contains("var authority = url.substring(authorityStart, authorityEnd).toLowerCase();"))
        assertTrue(script.contains("return \"DIRECT\""))
        assertTrue(script.contains("return \"PROXY 192.168.48.1:8080\""))
        assertEquals(1, script.split("return \"DIRECT\"").size - 1)
        assertEquals(1, script.split("return \"PROXY ").size - 1)
        assertTrue(PacScript.render(first).size < 4 * 1024)
        assertFalse(script.contains("session-token"))
        assertFalse(script.contains("password"))
        assertFalse(script.contains("dnsResolve"))
    }

    @Test
    fun validatesListenerPortsAndKeepsProxyAuthenticationInPageContract() {
        val binding = binding("192.168.48.1")
        val model = snapshot(binding, generation = 1L).guestPageModel()

        assertEquals(8081, ListenerPort.from(8081).number)
        assertTrue(runCatching { ListenerPort.from(0) }.isFailure)
        assertTrue(runCatching { ListenerPort.from(65_536) }.isFailure)
        assertTrue(model.proxyAuthenticationRequired)
        assertTrue(model.proxyAuthenticationUsesStandardChallenge)
        assertEquals("net2share", model.proxyAuthenticationUsername)
        assertTrue(model.manualFallbackWhenClientCannotAuthenticate)
        assertTrue(model.pacUrl!!.endsWith("/proxy.pac"))
        assertFalse(model.toString().contains("session-token"))
    }

    private fun snapshot(binding: HotspotInterfaceBinding, generation: Long) = SetupSessionSnapshot(
        generation = generation,
        setupEndpoint = SetupEndpoint.from(binding, 8081),
        proxyEndpoint = ProxyEndpoint.from(binding, 8080),
        setupListenerReady = true,
        proxyListenerReady = true,
        proxyTrafficReady = true,
        approvalState = SetupApprovalState.AwaitingRequest,
        pacEnabled = true,
    )

    private fun binding(address: String): HotspotInterfaceBinding = HotspotInterfaceBinding(
        address = InetAddress.getByName(address) as Inet4Address,
        prefixLength = 24,
        interfaceIndex = 1,
    )
}
