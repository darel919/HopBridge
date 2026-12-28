package com.github.darel919.net2share.update

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.github.darel919.net2share.hotspot.HotspotSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UpdatePersistenceUpgradeTest {
    @Test
    fun freshInstallStartsIdle() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(UpdateOperationGate.isSessionStopped(context))
    }

    @Test
    fun seedPreferenceBeforeUpgrade() {
        updatePreferences().edit().putString(ETAG_KEY, UPGRADE_MARKER).commit()
        assertEquals(UPGRADE_MARKER, updatePreferences().getString(ETAG_KEY, null))
    }

    @Test
    fun preferenceSurvivesPackageUpgrade() {
        assertEquals(UPGRADE_MARKER, updatePreferences().getString(ETAG_KEY, null))
        assertTrue(UpdateOperationGate.isSessionStopped(InstrumentationRegistry.getInstrumentation().targetContext))
    }

    @Test
    fun installAndStartClaimsAreMutuallyExclusive() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.getSharedPreferences("update_operation_gate", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        assertFalse(UpdateOperationGate.beginInstall(context, HotspotSnapshot.Starting, 1001L))
        assertTrue(UpdateOperationGate.beginInstall(context, HotspotSnapshot.Idle, 1001L))
        assertFalse(UpdateOperationGate.beginSession(context))
        UpdateOperationGate.finishInstall(context)
        assertTrue(UpdateOperationGate.beginSession(context))
        UpdateOperationGate.publishSessionSnapshot(context, HotspotSnapshot.Idle)
        assertTrue(UpdateOperationGate.beginInstall(context, HotspotSnapshot.Finished(0L, 0L, 0L), 1002L))
        UpdateOperationGate.finishInstall(context)
    }

    @Test
    fun discoversAndDownloadsLatestRelease() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val expectedVersion = InstrumentationRegistry.getArguments().getString("targetVersionName")
            ?: throw AssertionError("The expected release version was not provided.")
        UpdateScheduler.checkNow(context, allowMeteredDownload = true)
        val deadline = SystemClock.elapsedRealtime() + UPDATE_TIMEOUT_MILLIS
        var state = UpdateRepository.state(context)
        while (state.status != UpdateStatus.READY && state.status != UpdateStatus.FAILED && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(1_000L)
            state = UpdateRepository.state(context)
        }
        if (state.status != UpdateStatus.READY) fail(state.message ?: "The release updater did not finish.")
        assertEquals(expectedVersion, state.versionName)
        assertTrue(state.downloadedFile?.isFile == true)
    }

    private fun updatePreferences() = InstrumentationRegistry.getInstrumentation()
        .targetContext
        .getSharedPreferences(PREFERENCES_NAME, android.content.Context.MODE_PRIVATE)

    companion object {
        private const val PREFERENCES_NAME = "release_updates"
        private const val ETAG_KEY = "etag"
        private const val UPGRADE_MARKER = "net2share-upgrade-preference-check"
        private const val UPDATE_TIMEOUT_MILLIS = 240_000L
    }
}
