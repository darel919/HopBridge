package com.github.darel919.hopbridge.proxy.masque

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MasqueConnectUdpServerTest {
    @Test
    fun listenerPresentsTheSelectedUserCertificateAndReleasesSharedSessionQuota() {
        val port = availablePort()
        val identity = loadIdentity(port)
        val configuration = MasqueServerConfiguration(identity, template(port))
        val generation = MasqueGeneration(41)
        val currentGeneration = generation
        val quota = CountingSessionQuota()
        val listenerFailure = CountDownLatch(1)
        val endpoint = MasqueConnectUdpEndpoint(
            generation = generation,
            identity = identity,
            uriTemplate = configuration.uriTemplate,
            route = unavailableRoute(generation),
            approval = object : MasqueApprovalGate {
                override val generation = currentGeneration

                override fun authorize(peer: InetAddress): MasqueAdmission = MasqueAdmission.Disabled
            },
            limits = unavailableLimits(generation),
            sessionQuota = quota,
        )
        val server = MasqueConnectUdpServer(
            endpoint = endpoint,
            bindAddress = InetAddress.getLoopbackAddress(),
            port = port,
            onListenerFailure = listenerFailure::countDown,
        )
        server.use { runningServer ->
            val client = clientContext(identity.certificate)
                .socketFactory.createSocket(InetAddress.getLoopbackAddress(), runningServer.localPort) as SSLSocket
            try {
                client.soTimeout = 2_000
                runningServer.start()
                assertTrue(runningServer.isReady())
                client.startHandshake()
                assertArrayEquals(
                    identity.certificate.encoded,
                    (client.session.peerCertificates.single() as X509Certificate).encoded,
                )
                assertEquals(1, quota.active.get())
            } finally {
                client.close()
            }
            assertTrue(await { quota.active.get() == 0 })
            runningServer.close()
            assertFalse(runningServer.isReady())
        }
        assertEquals(0, quota.active.get())
        assertEquals(1L, listenerFailure.count)
    }

    @Test
    fun configurationRejectsAnAuthorityOutsideTheSelectedCertificate() {
        val identity = loadIdentity(8443)
        val failure = runCatching {
            MasqueServerConfiguration(identity, template(8444))
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
    }

    private fun loadIdentity(port: Int): MasqueTlsIdentity {
        val password = TEST_PASSWORD.toCharArray()
        val keyStore = KeyStore.getInstance("PKCS12")
        checkNotNull(javaClass.getResourceAsStream(TEST_KEYSTORE_RESOURCE)).use { input ->
            keyStore.load(input, password)
        }
        return try {
            MasqueTlsIdentity.fromUserKeyStore(
                authority = checkNotNull(MasqueAuthority.of("masque.test", port)),
                keyStore = keyStore,
                alias = TEST_ALIAS,
                keyPassword = password,
            )
        } finally {
            password.fill('\u0000')
        }
    }

    private fun clientContext(certificate: X509Certificate): SSLContext {
        val trustManager = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf(certificate)

            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                checkNotNull(chain)
                check(chain.isNotEmpty() && chain.first().encoded.contentEquals(certificate.encoded))
            }
        }
        return SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustManager), SecureRandom())
        }
    }

    private fun unavailableRoute(generation: MasqueGeneration) = object : MasqueRoute {
        override val generation = generation
        override val localAddresses = emptySet<InetAddress>()
        override fun isCurrent(): Boolean = true
        override fun onInvalidated(action: () -> Unit): AutoCloseable = AutoCloseable {}
        override fun resolve(host: String): List<InetAddress> = emptyList()
        override fun openConnectedDatagram(target: MasqueResolvedTarget): MasqueConnectedDatagram {
            throw IOException("The route is unavailable in this test.")
        }
    }

    private fun unavailableLimits(generation: MasqueGeneration) = object : MasqueTrafficLimits {
        override val generation = generation
        override fun isTrafficAllowed(): Boolean = true
        override fun onTrafficStopped(action: () -> Unit): AutoCloseable = AutoCloseable {}
        override fun reserve(
            peer: InetAddress,
            target: MasqueResolvedTarget,
            direction: MasqueDirection,
            payloadBytes: Int,
        ): MasquePayloadReservation? = null
    }

    private fun availablePort(): Int = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

    private fun template(port: Int): String =
        "https://masque.test:$port/.well-known/masque/udp/{target_host}/{target_port}/"

    private fun await(condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    private class CountingSessionQuota : MasqueSessionQuota {
        val active = AtomicInteger()

        override fun tryAcquire(): Boolean {
            active.incrementAndGet()
            return true
        }

        override fun release() {
            active.decrementAndGet()
        }
    }

    private companion object {
        const val TEST_ALIAS = "hopbridge-masque-test"
        const val TEST_KEYSTORE_RESOURCE = "/masque-test-identity.p12"
        const val TEST_PASSWORD = "testpass"
    }
}
