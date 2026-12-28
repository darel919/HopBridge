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
    private val reserveBytes: (Int) -> Int,
    private val limitExhausted: () -> Boolean,
    private val onBytes: (toInternet: Boolean, count: Int) -> Unit,
    private val onByteLimit: () -> Unit,
    private val onComplete: () -> Unit,
) {
    private val finishedDirections = AtomicInteger(0)
    private val lastActivity = AtomicLong(System.nanoTime())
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
                        finish()
                        return
                    }
                    continue
                }
                if (count < 0) break
                if (count == 0) continue
                val allowed = reserveBytes(count)
                if (allowed == 0) {
                    onByteLimit()
                    finish()
                    return
                }
                output.write(buffer, 0, allowed)
                output.flush()
                lastActivity.set(System.nanoTime())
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
        runCatching { client.close() }
        runCatching { upstream.close() }
        onComplete()
    }

    private companion object {
        const val BUFFER_SIZE = 8 * 1024
        const val IDLE_TIMEOUT_NANOS = 5 * 60 * 1_000_000_000L
    }
}
