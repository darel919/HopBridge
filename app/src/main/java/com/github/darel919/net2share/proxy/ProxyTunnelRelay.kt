package com.github.darel919.net2share.proxy

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal enum class ProxyTunnelRelayReservation {
    RESERVED,
    REJECTED,
}

internal enum class ProxyTunnelTermination(val diagnosticCategory: String) {
    ORDERLY_EOF("tunnel_orderly_eof"),
    CLIENT_RESET("tunnel_client_reset"),
    UPSTREAM_RESET("tunnel_upstream_reset"),
    IDLE_TIMEOUT("tunnel_idle_timeout"),
    HALF_CLOSE_TIMEOUT("tunnel_half_close_timeout"),
    BYTE_LIMIT("tunnel_byte_limit"),
    LOCAL_CANCEL("tunnel_local_cancel"),
    RELAY_FAILURE("tunnel_relay_failure"),
}

internal class ProxyTunnelRelay(
    private val client: Socket,
    private val clientInput: InputStream,
    private val upstream: Socket,
    private val relayExecutor: Executor,
    private val flowSchedulers: ProxyFlowSchedulers,
    private val reserveBytes: (Int) -> Int,
    private val limitExhausted: () -> Boolean,
    private val onBytes: (toInternet: Boolean, count: Int) -> Unit,
    private val onByteLimit: () -> Unit,
    private val onComplete: () -> Unit,
    private val onTerminal: (ProxyTunnelTermination) -> Unit = {},
    private val onUpstreamFailure: (String) -> Unit,
) {
    private val flow = ProxyFlow()
    private val startBarrier = CountDownLatch(1)
    private val finishedDirections = AtomicInteger(0)
    private val lastActivity = AtomicLong(System.nanoTime())
    private val halfCloseDeadline = AtomicLong(0L)
    private val requestSent = AtomicBoolean(false)
    private val responseReceived = AtomicBoolean(false)
    private val upstreamFailureReported = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    @Volatile private var launchState = LaunchState.PREPARING

    fun reserve(): ProxyTunnelRelayReservation {
        synchronized(this) {
            if (launchState != LaunchState.PREPARING) return ProxyTunnelRelayReservation.REJECTED
            launchState = LaunchState.RESERVED
        }
        try {
            relayExecutor.execute {
                runAfterCommit(ProxyTunnelTermination.CLIENT_RESET) {
                    relay(clientInput, upstream, true)
                }
            }
            relayExecutor.execute {
                runAfterCommit(ProxyTunnelTermination.UPSTREAM_RESET) {
                    relay(upstream.getInputStream(), client, false)
                }
            }
        } catch (failure: RejectedExecutionException) {
            abortBeforeCommit()
            return ProxyTunnelRelayReservation.REJECTED
        } catch (failure: RuntimeException) {
            abortBeforeCommit()
            return ProxyTunnelRelayReservation.REJECTED
        }
        return ProxyTunnelRelayReservation.RESERVED
    }

    fun commit(): Boolean = synchronized(this) {
        if (launchState != LaunchState.RESERVED) return@synchronized false
        launchState = LaunchState.COMMITTED
        startBarrier.countDown()
        true
    }

    fun abortBeforeCommit() {
        synchronized(this) {
            if (launchState == LaunchState.PREPARING || launchState == LaunchState.RESERVED) {
                launchState = LaunchState.ABORTED
            }
            startBarrier.countDown()
        }
    }

    private fun runAfterCommit(sourceReset: ProxyTunnelTermination, action: () -> Unit) {
        try {
            startBarrier.await()
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            val abortedBeforeCommit = synchronized(this) {
                if (launchState == LaunchState.PREPARING || launchState == LaunchState.RESERVED) {
                    launchState = LaunchState.ABORTED
                    true
                } else {
                    false
                }
            }
            if (abortedBeforeCommit) startBarrier.countDown() else finish(ProxyTunnelTermination.LOCAL_CANCEL)
            return
        }
        if (launchState != LaunchState.COMMITTED) return
        try {
            action()
        } catch (failure: IOException) {
            val termination = resetTermination(sourceReset)
            if (termination == ProxyTunnelTermination.UPSTREAM_RESET) {
                reportUpstreamFailure("Upstream read failed")
            }
            finish(termination)
        } catch (failure: RuntimeException) {
            finish(ProxyTunnelTermination.RELAY_FAILURE)
        }
    }

    private fun relay(input: InputStream, target: Socket, toInternet: Boolean) {
        val sourceReset = if (toInternet) ProxyTunnelTermination.CLIENT_RESET else ProxyTunnelTermination.UPSTREAM_RESET
        val targetReset = if (toInternet) ProxyTunnelTermination.UPSTREAM_RESET else ProxyTunnelTermination.CLIENT_RESET
        try {
            val output = target.getOutputStream()
            val buffer = ByteArray(BUFFER_SIZE)
            while (!closed.get()) {
                if (halfCloseExpired()) {
                    finish(ProxyTunnelTermination.HALF_CLOSE_TIMEOUT)
                    return
                }
                val count = readChunk(input, buffer, toInternet, sourceReset) ?: return
                if (count == 0) continue
                if (count < 0) {
                    finishHalfClose(target, toInternet)
                    return
                }
                if (!forwardChunk(output, buffer, count, toInternet)) return
            }
        } catch (failure: IOException) {
            val termination = resetTermination(targetReset)
            if (toInternet && termination == ProxyTunnelTermination.UPSTREAM_RESET) {
                reportUpstreamFailure("Upstream write failed")
            }
            finish(termination)
        } finally {
            if (finishedDirections.incrementAndGet() == 2) finish(ProxyTunnelTermination.ORDERLY_EOF)
        }
    }

    private fun readChunk(
        input: InputStream,
        buffer: ByteArray,
        toInternet: Boolean,
        sourceReset: ProxyTunnelTermination,
    ): Int? = try {
        input.read(buffer)
    } catch (failure: SocketTimeoutException) {
        if (halfCloseExpired()) {
            finish(ProxyTunnelTermination.HALF_CLOSE_TIMEOUT)
            null
        } else if (System.nanoTime() - lastActivity.get() >= IDLE_TIMEOUT_NANOS) {
            if (!toInternet && requestSent.get() && !responseReceived.get() && !closed.get()) {
                reportUpstreamFailure("No upstream response before idle timeout")
            }
            finish(ProxyTunnelTermination.IDLE_TIMEOUT)
            null
        } else {
            0
        }
    } catch (failure: IOException) {
        val termination = resetTermination(sourceReset)
        if (!toInternet && termination == ProxyTunnelTermination.UPSTREAM_RESET) {
            reportUpstreamFailure("Upstream read failed")
        }
        finish(termination)
        null
    }

    private fun finishHalfClose(target: Socket, toInternet: Boolean) {
        if (!toInternet && requestSent.get() && !responseReceived.get() && !closed.get() && !upstream.isClosed) {
            reportUpstreamFailure("Upstream closed without a response")
        }
        halfCloseDeadline.compareAndSet(0L, System.nanoTime() + HALF_CLOSE_TIMEOUT_NANOS)
        runCatching { target.shutdownOutput() }
    }

    private fun forwardChunk(output: OutputStream, buffer: ByteArray, count: Int, toInternet: Boolean): Boolean {
        if (!toInternet) responseReceived.set(true)
        val allowed = reserveBytes(count)
        if (allowed == 0) {
            onByteLimit()
            finish(ProxyTunnelTermination.BYTE_LIMIT)
            return false
        }
        val wrote = if (toInternet) {
            flowSchedulers.writeToInternet(flow, output, buffer, 0, allowed)
        } else {
            flowSchedulers.writeFromInternet(flow, output, buffer, 0, allowed)
        }
        if (!wrote) {
            finish(ProxyTunnelTermination.LOCAL_CANCEL)
            return false
        }
        lastActivity.set(System.nanoTime())
        if (toInternet) requestSent.set(true)
        onBytes(toInternet, allowed)
        if (allowed < count || limitExhausted()) {
            onByteLimit()
            finish(ProxyTunnelTermination.BYTE_LIMIT)
            return false
        }
        return true
    }

    private fun resetTermination(termination: ProxyTunnelTermination): ProxyTunnelTermination =
        if (client.isClosed || upstream.isClosed) ProxyTunnelTermination.LOCAL_CANCEL else termination

    private fun halfCloseExpired(): Boolean {
        val deadline = halfCloseDeadline.get()
        return deadline != 0L && System.nanoTime() >= deadline
    }

    private fun reportUpstreamFailure(reason: String) {
        if (!upstreamFailureReported.compareAndSet(false, true)) return
        runCatching { onUpstreamFailure(reason) }
    }

    private fun finish(termination: ProxyTunnelTermination) {
        if (!closed.compareAndSet(false, true)) return
        flowSchedulers.cancel(flow)
        runCatching { client.close() }
        runCatching { upstream.close() }
        runCatching { onTerminal(termination) }
        runCatching { onComplete() }
    }

    private enum class LaunchState {
        PREPARING,
        RESERVED,
        COMMITTED,
        ABORTED,
    }

    private companion object {
        const val BUFFER_SIZE = 8 * 1024
        const val IDLE_TIMEOUT_NANOS = 5 * 60 * 1_000_000_000L
        const val HALF_CLOSE_TIMEOUT_NANOS = 5 * 60 * 1_000_000_000L
    }
}
