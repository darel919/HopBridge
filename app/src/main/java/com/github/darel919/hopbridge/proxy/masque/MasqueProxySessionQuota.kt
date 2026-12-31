package com.github.darel919.hopbridge.proxy.masque

import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger

internal class MasqueProxySessionQuota(
    private val permits: Semaphore,
    private val activeStreams: AtomicInteger,
    private val isTrafficAllowed: () -> Boolean,
) : MasqueSessionQuota {
    override fun tryAcquire(): Boolean {
        if (!isTrafficAllowed() || !permits.tryAcquire()) return false
        if (!isTrafficAllowed()) {
            permits.release()
            return false
        }
        activeStreams.incrementAndGet()
        return true
    }

    override fun release() {
        activeStreams.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
        permits.release()
    }
}
