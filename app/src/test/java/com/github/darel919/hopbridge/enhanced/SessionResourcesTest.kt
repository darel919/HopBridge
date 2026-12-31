package com.github.darel919.hopbridge.enhanced

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionResourcesTest {

    @Test
    fun prepareHandoffAndReleaseUseFailClosedOrder() {
        val events = mutableListOf<String>()
        val resources = SessionResources(FakePrivilegedPort(events), FakeDatapath(events))

        val prepared = resources.prepare()
        resources.handoffDatapathTo(1L, 81L)
        resources.handoffDatapathTo(2L, 82L)
        val cleanup = resources.release()

        assertEquals("testtun0", prepared.interfaceName)
        assertEquals(71L, prepared.testNetworkHandle)
        assertTrue(cleanup.isEmpty())
        assertEquals(SessionResourceState.IDLE, resources.state)
        assertEquals(
            listOf(
                "create",
                "await:10000",
                "duplicate",
                "start-blocked:16:1500",
                "route:1:81",
                "prefer:true:1:81",
                "block:1",
                "route:2:82",
                "prefer:true:2:82",
                "block:2",
                "stop",
                "prefer:false:2:0",
                "release",
                "close-fd",
            ),
            events,
        )
    }

    @Test
    fun zeroRouteHandleLeavesDatapathBlockedAndDoesNotEnablePreference() {
        val events = mutableListOf<String>()
        val resources = SessionResources(FakePrivilegedPort(events), FakeDatapath(events))
        resources.prepare()

        val failure = runCatching { resources.handoffDatapathTo(1L, 0L) }.exceptionOrNull()
        val cleanup = resources.release()

        assertTrue(failure is IllegalArgumentException)
        assertFalse(events.any { it.startsWith("prefer:true") })
        assertTrue(cleanup.isEmpty())
        assertEquals(SessionResourceState.IDLE, resources.state)
    }

    @Test
    fun preferenceFailureBlocksAndReleasesEveryResource() {
        val events = mutableListOf<String>()
        val privileged = FakePrivilegedPort(events).apply { failEnablePreference = true }
        val resources = SessionResources(privileged, FakeDatapath(events))
        resources.prepare()

        val failure = runCatching { resources.handoffDatapathTo(1L, 81L) }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals(SessionResourceState.IDLE, resources.state)
        assertTrue(events.contains("block:1"))
        assertTrue(events.contains("stop"))
        assertTrue(events.contains("prefer:false:1:0"))
        assertTrue(events.contains("release"))
        assertTrue(events.contains("close-fd"))
    }

    @Test
    fun cleanupFailureCanBeRetriedAndOtherResourcesAreStillReleased() {
        val events = mutableListOf<String>()
        val datapath = FakeDatapath(events).apply { failStop = true }
        val resources = SessionResources(FakePrivilegedPort(events), datapath)
        resources.prepare()
        resources.handoffDatapathTo(1L, 81L)

        val firstCleanup = resources.release()

        assertEquals(SessionResourceState.CLEANUP_REQUIRED, resources.state)
        assertTrue(firstCleanup.any { it.startsWith("stop datapath:") })
        assertTrue(events.contains("prefer:false:1:0"))
        assertTrue(events.contains("release"))
        assertTrue(events.contains("close-fd"))

        datapath.failStop = false
        val secondCleanup = resources.release()

        assertTrue(secondCleanup.isEmpty())
        assertEquals(SessionResourceState.IDLE, resources.state)
    }

    @Test
    fun staleOrRepeatedRouteEpochIsRejectedWithoutChangingCurrentRoute() {
        val events = mutableListOf<String>()
        val resources = SessionResources(FakePrivilegedPort(events), FakeDatapath(events))
        resources.prepare()
        resources.handoffDatapathTo(4L, 81L)

        val failure = runCatching { resources.handoffDatapathTo(4L, 82L) }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals(1, events.count { it == "route:4:81" })
        assertFalse(events.contains("route:4:82"))
        resources.release()
    }

    private class FakePrivilegedPort(
        private val events: MutableList<String>,
    ) : PrivilegedTestNetworkPort {
        var failEnablePreference = false

        override fun createTestTun(): String {
            events += "create"
            return "testtun0"
        }

        override fun duplicateTunFileDescriptor(): OwnedTunFileDescriptor {
            events += "duplicate"
            return OwnedTunFileDescriptor(16) { events += "close-fd" }
        }

        override fun awaitTestNetworkHandle(timeoutMillis: Int): Long {
            events += "await:$timeoutMillis"
            return 71L
        }

        override fun setPreferTestNetworks(prefer: Boolean, routeEpoch: Long, networkHandle: Long) {
            events += "prefer:$prefer:$routeEpoch:$networkHandle"
            if (prefer && failEnablePreference) throw IllegalStateException("preference rejected")
        }

        override fun releaseTestNetwork() {
            events += "release"
        }
    }

    private class FakeDatapath(
        private val events: MutableList<String>,
    ) : DatapathHandoff {
        var failStop = false

        override fun startBlocked(tunFileDescriptor: Int, mtu: Int) {
            events += "start-blocked:$tunFileDescriptor:$mtu"
        }

        override fun setRoute(epoch: Long, networkHandle: Long) {
            events += "route:$epoch:$networkHandle"
        }

        override fun block(epoch: Long) {
            events += "block:$epoch"
        }

        override fun stop() {
            events += "stop"
            if (failStop) throw IllegalStateException("native stop failed")
        }
    }
}
