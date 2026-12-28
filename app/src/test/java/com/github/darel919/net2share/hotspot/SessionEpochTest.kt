package com.github.darel919.net2share.hotspot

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
}
