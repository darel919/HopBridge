package com.github.darel919.net2share.proxy

import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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
    private val onUpstreamFailure: (String) -> Unit,
) {
    private val flow = ProxyFlow()
    private val finishedDirections = AtomicInteger(0)
    private val lastActivity = AtomicLong(System.nanoTime())
    private val requestSent = AtomicBoolean(false)
    private val responseReceived = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    fun start() {
        val clientToInternet = Runnable {
            relay(clientInput, upstream, true)
        }
        val internetToClient = Runnable {
            runCatching { relay(upstream.getInputStream(), client, false) }.onFailure { finish() }
        }
        try {
            relayExecutor.execute(clientToInternet)
            relayExecutor.execute(internetToClient)
        } catch (failure: RejectedExecutionException) {
            finish()
        }
    }

    private fun relay(input: InputStream, target: Socket, toInternet: Boolean) {
        try {
            val output = target.getOutputStream()
            val buffer = ByteArray(BUFFER_SIZE)
            while (!closed.get()) {
                val count = try {
                    input.read(buffer)
                } catch (failure: SocketTimeoutException) {
                    if (System.nanoTime() - lastActivity.get() >= IDLE_TIMEOUT_NANOS) {
                        if (!toInternet && requestSent.get() && !responseReceived.get() && !closed.get()) {
                            onUpstreamFailure("No upstream response before idle timeout")
                        }
                        finish()
                        return
                    }
                    continue
                } catch (failure: IOException) {
                    if (!toInternet && !closed.get()) onUpstreamFailure("Upstream read failed")
                    throw failure
                }
                if (count < 0) {
                    if (!toInternet && requestSent.get() && !responseReceived.get() && !closed.get()) {
                        onUpstreamFailure("Upstream closed without a response")
                    }
                    break
                }
                if (count == 0) continue
                if (!toInternet) responseReceived.set(true)
                val allowed = reserveBytes(count)
                if (allowed == 0) {
                    onByteLimit()
                    finish()
                    return
                }
                val wrote = if (toInternet) {
                    flowSchedulers.writeToInternet(flow, output, buffer, 0, allowed)
                } else {
                    flowSchedulers.writeFromInternet(flow, output, buffer, 0, allowed)
                }
                if (!wrote) {
                    finish()
                    return
                }
                lastActivity.set(System.nanoTime())
                if (toInternet) requestSent.set(true)
                onBytes(toInternet, allowed)
                if (allowed < count || limitExhausted()) {
                    onByteLimit()
                    finish()
                    return
                }
            }
            runCatching { target.shutdownOutput() }
        } catch (failure: IOException) {
            finish()
            return
        } finally {
            if (finishedDirections.incrementAndGet() == 2) finish()
        }
    }

    private fun finish() {
        if (!closed.compareAndSet(false, true)) return
        flowSchedulers.cancel(flow)
        runCatching { client.close() }
        runCatching { upstream.close() }
        onComplete()
    }

    private companion object {
        const val BUFFER_SIZE = 8 * 1024
        const val IDLE_TIMEOUT_NANOS = 5 * 60 * 1_000_000_000L
    }
}
