package com.github.darel919.net2share.enhanced

import com.github.darel919.net2share.hotspot.UpstreamPolicy
import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EnhancedSessionCoordinatorTest {

    private val directExecutor = Executor { command -> command.run() }
    private val noopDelay: (Long, () -> Unit) -> Unit = { _, _ -> }

    private fun coordinator(
        accessState: ShizukuAccess.State,
        probeMask: Int? = null,
        permissionRequestResult: Boolean = true,
    ): EnhancedSessionCoordinator {
        val probe: ((Int?) -> Unit) -> Unit = { callback -> callback(probeMask) }
        return EnhancedSessionCoordinator(
            context = null,
            probeAccessState = { accessState },
            requestPermission = { permissionRequestResult },
            bindAndProbe = probe,
            actor = directExecutor,
            scheduleDelayed = noopDelay,
        )
    }

    @Test
    fun missingShizukuFailsClosedWithoutStarting() {
        val states = mutableListOf<EnhancedSessionState>()
        val coordinator = coordinator(ShizukuAccess.State.NOT_INSTALLED).also {
            it.setListener { state, _ -> states += state }
        }

        coordinator.start(UpstreamPolicy.VPN_REQUIRED)

        assertEquals(EnhancedSessionState.ERROR, coordinator.currentState)
        assertTrue(states.contains(EnhancedSessionState.CHECKING))
        coordinator.close()
    }

    @Test
    fun missingCapabilitiesReportsUnsupported() {
        var reason: String? = null
        val coordinator = coordinator(
            ShizukuAccess.State.READY,
            probeMask = CapabilityProbe.CAP_SHELL_UID,
        ).also {
            it.setListener { _, message -> if (message != null) reason = message }
        }

        coordinator.start(UpstreamPolicy.VPN_REQUIRED)

        assertEquals(EnhancedSessionState.ERROR, coordinator.currentState)
        assertTrue(reason?.contains("does not support") == true)
        coordinator.close()
    }

    @Test
    fun readyProbeStillFailsClosedBecauseBackendIsNotEnabled() {
        var reason: String? = null
        val coordinator = coordinator(
            ShizukuAccess.State.READY,
            probeMask = CapabilityProbe.REQUIRED_MASK,
        ).also {
            it.setListener { _, message -> if (message != null) reason = message }
        }

        coordinator.start(UpstreamPolicy.VPN_REQUIRED)

        assertEquals(EnhancedSessionState.ERROR, coordinator.currentState)
        assertTrue(reason?.contains("not enabled in this build") == true)
        coordinator.close()
    }

    @Test
    fun permissionRequiredTransitionsToNeedsPermission() {
        val coordinator = coordinator(ShizukuAccess.State.PERMISSION_REQUIRED)

        coordinator.start(UpstreamPolicy.VPN_REQUIRED)

        assertEquals(EnhancedSessionState.NEEDS_PERMISSION, coordinator.currentState)
        coordinator.close()
    }

    @Test
    fun stopFromIdleStaysIdle() {
        val coordinator = coordinator(ShizukuAccess.State.READY, probeMask = null)

        coordinator.stop()

        assertEquals(EnhancedSessionState.IDLE, coordinator.currentState)
        coordinator.close()
    }
}
