package com.github.darel919.hopbridge.hotspot

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionEpochTest {
    @Test
    fun invalidatesCallbacksFromPreviousSession() {
        val epoch = SessionEpoch()
        val first = epoch.advance()
        val second = epoch.advance()

        assertFalse(epoch.isCurrent(first))
        assertTrue(epoch.isCurrent(second))
    }

    @Test
    fun cleanupFailureKeepsStopAvailableInsteadOfRetry() {
        assertTrue(HotspotSnapshot.Failed("Waiting for Android cleanup.", cleanupRequired = true).hasStoppableSession)
        assertFalse(HotspotSnapshot.Failed("Startup failed.").hasStoppableSession)
    }
}
