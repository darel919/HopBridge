package com.github.darel919.hopbridge.hotspot

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.IBinder
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.github.darel919.hopbridge.MainActivity
import com.github.darel919.hopbridge.update.UpdateOperationGate
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DedicatedLabAcceptanceTest {
    @Test
    fun startsRealHotspotAndWaitsForControlledSourceProbe() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val probeEndpoint = InstrumentationRegistry.getArguments().getString(PROBE_ENDPOINT_ARGUMENT)
            ?: throw AssertionError("The dedicated lab controlled probe URL was not provided.")
        assertLabPrerequisites(context)
        instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        LocalOnlyHotspotService.start(
            context,
            allowMetered = false,
            byteLimit = null,
            verificationEndpoint = probeEndpoint,
            requireGuestApproval = true,
        )
        try {
            withService(context) { service ->
                val active = waitForActive(service) { it.proxyReady && it.externalObservation != null }
                assertTrue(active.verificationEnabled)
                publishPrivateSessionFixture(active)
            }
        } catch (failure: Throwable) {
            LocalOnlyHotspotService.stop(context)
            throw failure
        }
    }

    @Test
    fun approvesPendingGuestAddressFromRealHotspotProxy() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withService(context) { service ->
            val active = waitForActive(service) { it.approvalPending }
            assertTrue(active.approvalPending)
            assertTrue(service.approvePendingPeer())
        }
    }

    @Test
    fun recordsSuccessfulControlledHttpsRelay() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withService(context) { service ->
            val active = waitForActive(service) {
                it.hasExchangedBytes && it.externalObservation != null && it.proxyReady
            }
            assertTrue(active.bytesToInternet > 0L)
            assertTrue(active.bytesFromInternet > 0L)
            assertTrue(active.externalObservation != null)
            publishPrivateMetrics(active)
        }
    }

    @Test
    fun completesTenRealHotspotStartStopCycles() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertLabPrerequisites(context)
        instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val durationsMillis = mutableListOf<Long>()
        withService(context) { service ->
            repeat(START_STOP_CYCLE_COUNT) {
                val cycleStartedAt = SystemClock.elapsedRealtime()
                LocalOnlyHotspotService.start(
                    context,
                    allowMetered = false,
                    byteLimit = null,
                    verificationEndpoint = null,
                    requireGuestApproval = false,
                )
                waitForActive(service) { true }
                service.stopHotspotSession()
                waitForStopped(service)
                durationsMillis += SystemClock.elapsedRealtime() - cycleStartedAt
                publishPrivateCycleMetrics(durationsMillis)
            }
        }
    }

    @Test
    fun stopsTheOwnedLabHotspotSession() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withService(context) { service ->
            service.stopHotspotSession()
            waitForStopped(service)
            assertTrue(UpdateOperationGate.isSessionStopped(context))
        }
        fixtureFile().delete()
        metricsFile().delete()
        cycleMetricsFile().delete()
    }

    private fun assertLabPrerequisites(context: Context) {
        assertTrue(
            "Provision precise location permission on the dedicated tablet; this harness does not grant it.",
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED,
        )
        val locationManager = checkNotNull(context.getSystemService(LocationManager::class.java))
        assertTrue("Enable Location Services on the dedicated tablet; this harness does not change it.", locationManager.isLocationEnabled)
        assertTrue("The dedicated tablet must report Wi-Fi hardware.", context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI))
        val notifications = checkNotNull(context.getSystemService(NotificationManager::class.java))
        assertTrue("Enable HopBridge notifications on the dedicated tablet; this harness does not change it.", notifications.areNotificationsEnabled())
        assertTrue("Stop any existing HopBridge session before the dedicated lab run.", UpdateOperationGate.isSessionStopped(context))
    }

    private fun withService(context: Context, action: (LocalOnlyHotspotService) -> Unit) {
        val connected = CountDownLatch(1)
        var service: LocalOnlyHotspotService? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                service = (binder as? LocalOnlyHotspotService.HotspotBinder)?.service()
                connected.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                service = null
            }
        }
        assertTrue(context.bindService(Intent(context, LocalOnlyHotspotService::class.java), connection, Context.BIND_AUTO_CREATE))
        try {
            assertTrue("The foreground sharing service did not bind.", connected.await(SERVICE_BIND_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS))
            action(checkNotNull(service))
        } finally {
            context.unbindService(connection)
        }
    }

    private fun waitForActive(
        service: LocalOnlyHotspotService,
        condition: (HotspotSnapshot.Active) -> Boolean,
    ): HotspotSnapshot.Active {
        val deadline = SystemClock.elapsedRealtime() + SESSION_TIMEOUT_MILLIS
        var current = service.snapshot()
        while (SystemClock.elapsedRealtime() < deadline) {
            if (current is HotspotSnapshot.Active && condition(current)) return current
            if (current is HotspotSnapshot.Failed) throw AssertionError(current.message)
            if (current is HotspotSnapshot.Paused) throw AssertionError(current.reason)
            SystemClock.sleep(POLL_INTERVAL_MILLIS)
            current = service.snapshot()
        }
        throw AssertionError("The physical hotspot session did not reach the expected state: ${current::class.simpleName}.")
    }

    private fun waitForStopped(service: LocalOnlyHotspotService) {
        val deadline = SystemClock.elapsedRealtime() + STOP_TIMEOUT_MILLIS
        while (SystemClock.elapsedRealtime() < deadline) {
            val current = service.snapshot()
            if (current == HotspotSnapshot.Idle || current is HotspotSnapshot.Finished) return
            if (current is HotspotSnapshot.Failed) throw AssertionError(current.message)
            SystemClock.sleep(POLL_INTERVAL_MILLIS)
        }
        throw AssertionError("The service did not release its session after Stop.")
    }

    private fun publishPrivateSessionFixture(active: HotspotSnapshot.Active) {
        val payload = JSONObject()
            .put("ssid", active.ssid)
            .put("wifiPassword", active.passphrase)
            .put("proxyHost", active.proxyHost)
            .put("proxyPort", active.proxyPort)
            .put("probeAddressFamily", active.externalObservation?.addressFamily)
        fixtureFile().writeText(payload.toString(), Charsets.UTF_8)
    }

    private fun publishPrivateMetrics(active: HotspotSnapshot.Active) {
        val payload = JSONObject()
            .put("bytesToInternet", active.bytesToInternet)
            .put("bytesFromInternet", active.bytesFromInternet)
            .put("tabletProbeAddressFamily", active.externalObservation?.addressFamily)
        metricsFile().writeText(payload.toString(), Charsets.UTF_8)
    }

    private fun publishPrivateCycleMetrics(durationsMillis: List<Long>) {
        val payload = JSONObject()
            .put("cycleCount", durationsMillis.size)
            .put("durationsMillis", org.json.JSONArray(durationsMillis))
        cycleMetricsFile().writeText(payload.toString(), Charsets.UTF_8)
    }

    private fun fixtureFile(): File = File(InstrumentationRegistry.getInstrumentation().context.cacheDir, FIXTURE_FILE_NAME)
    private fun metricsFile(): File = File(InstrumentationRegistry.getInstrumentation().context.cacheDir, METRICS_FILE_NAME)
    private fun cycleMetricsFile(): File = File(InstrumentationRegistry.getInstrumentation().context.cacheDir, CYCLE_METRICS_FILE_NAME)

    private companion object {
        const val PROBE_ENDPOINT_ARGUMENT = "hopbridgeLabProbeUrl"
        const val FIXTURE_FILE_NAME = "hopbridge-lab-session.json"
        const val METRICS_FILE_NAME = "hopbridge-lab-metrics.json"
        const val CYCLE_METRICS_FILE_NAME = "hopbridge-lab-cycles.json"
        const val START_STOP_CYCLE_COUNT = 10
        const val SERVICE_BIND_TIMEOUT_MILLIS = 10_000L
        const val SESSION_TIMEOUT_MILLIS = 90_000L
        const val STOP_TIMEOUT_MILLIS = 10_000L
        const val POLL_INTERVAL_MILLIS = 250L
    }
}
