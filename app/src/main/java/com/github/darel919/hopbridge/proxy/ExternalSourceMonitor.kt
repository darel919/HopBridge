package com.github.darel919.hopbridge.proxy

import android.net.Network
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class ExternalSourceMonitor(
    network: Network,
    private val endpoint: String,
    private val onResult: (Result<ExternalProbeResult>) -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { work ->
        Thread(work, "hopbridge-source-observer").apply { isDaemon = true }
    }
    private val probe = OperatorEndpointProbe(network)

    fun start() {
        executor.scheduleWithFixedDelay(::check, 0, CHECK_INTERVAL_SECONDS, TimeUnit.SECONDS)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        probe.cancel()
        executor.shutdownNow()
    }

    private fun check() {
        if (closed.get()) return
        val result = runCatching { probe.check(endpoint) }
        if (!closed.get()) onResult(result)
    }

    private companion object {
        const val CHECK_INTERVAL_SECONDS = 30L
    }
}
