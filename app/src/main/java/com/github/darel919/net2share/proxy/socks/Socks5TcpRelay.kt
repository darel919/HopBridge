package com.github.darel919.net2share.proxy.socks

import com.github.darel919.net2share.proxy.ProxyFlow
import com.github.darel919.net2share.proxy.ProxyFlowSchedulers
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

internal enum class Socks5TcpRelayTermination {
    ORDERLY_EOF,
    CLIENT_RESET,
    UPSTREAM_RESET,
    IDLE_TIMEOUT,
    HALF_CLOSE_TIMEOUT,
    BYTE_LIMIT,
    LOCAL_CANCEL,
    RELAY_FAILURE,
}

internal class Socks5TcpRelay(
    private val client: Socket,
    private val upstream: Socket,
    private val peerAddress: java.net.InetAddress,
    private val destination: Socks5Endpoint,
    private val relayExecutor: Executor,
    private val flowSchedulers: ProxyFlowSchedulers,
    private val byteBudget: Socks5ByteBudget,
    private val isActive: () -> Boolean,
    private val onByteLimit: () -> Unit,
    private val onComplete: () -> Unit,
    private val onTerminal: (Socks5TcpRelayTermination) -> Unit,
) {
    private val flow = ProxyFlow()
    private val launchBarrier = CountDownLatch(1)
    private val finishedDirections = AtomicInteger(0)
    private val lastActivityNanos = AtomicLong(System.nanoTime())
    private val halfCloseDeadlineNanos = AtomicLong(0L)
    private val closed = AtomicBoolean(false)
    @Volatile private var launchState = LaunchState.PREPARING

    fun reserve(): Boolean {
        synchronized(this) {
            if (launchState != LaunchState.PREPARING) return false
            launchState = LaunchState.RESERVED
        }
        try {
            relayExecutor.execute { runAfterCommit { relay(client.getInputStream(), upstream, true) } }
            relayExecutor.execute { runAfterCommit { relay(upstream.getInputStream(), client, false) } }
        } catch (failure: RejectedExecutionException) {
            abortBeforeCommit()
            return false
        } catch (failure: RuntimeException) {
            abortBeforeCommit()
            return false
        }
        return true
    }

    fun commit(): Boolean = synchronized(this) {
        if (launchState != LaunchState.RESERVED) return@synchronized false
        launchState = LaunchState.COMMITTED
        launchBarrier.countDown()
        true
    }

    fun abortBeforeCommit() {
        synchronized(this) {
            if (launchState == LaunchState.PREPARING || launchState == LaunchState.RESERVED) {
                launchState = LaunchState.ABORTED
            }
            launchBarrier.countDown()
        }
    }

    private fun runAfterCommit(action: () -> Unit) {
        try {
            launchBarrier.await()
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            finish(Socks5TcpRelayTermination.LOCAL_CANCEL)
            return
        }
        if (launchState != LaunchState.COMMITTED) return
        try {
            action()
        } catch (failure: IOException) {
            finish(Socks5TcpRelayTermination.RELAY_FAILURE)
        } catch (failure: RuntimeException) {
            finish(Socks5TcpRelayTermination.RELAY_FAILURE)
        }
    }

    private fun relay(input: InputStream, target: Socket, toInternet: Boolean) {
        val buffer = ByteArray(BUFFER_SIZE)
        try {
            while (!closed.get()) {
                if (!isActive()) {
                    finish(Socks5TcpRelayTermination.LOCAL_CANCEL)
                    return
                }
                if (halfCloseExpired()) {
                    finish(Socks5TcpRelayTermination.HALF_CLOSE_TIMEOUT)
                    return
                }
                val count = readNext(input, buffer, toInternet) ?: return
                if (count == 0) continue
                if (count < 0) {
                    finishDirection(target)
                    return
                }
                if (!forward(target.getOutputStream(), buffer, count, toInternet)) return
            }
        } catch (failure: IOException) {
            val reason = if (toInternet) Socks5TcpRelayTermination.CLIENT_RESET else Socks5TcpRelayTermination.UPSTREAM_RESET
            finish(if (client.isClosed || upstream.isClosed) Socks5TcpRelayTermination.LOCAL_CANCEL else reason)
        } finally {
            if (finishedDirections.incrementAndGet() == 2) finish(Socks5TcpRelayTermination.ORDERLY_EOF)
        }
    }

    private fun readNext(input: InputStream, buffer: ByteArray, toInternet: Boolean): Int? = try {
        input.read(buffer)
    } catch (failure: SocketTimeoutException) {
        if (halfCloseExpired()) {
            finish(Socks5TcpRelayTermination.HALF_CLOSE_TIMEOUT)
            null
        } else if (System.nanoTime() - lastActivityNanos.get() >= IDLE_TIMEOUT_NANOS) {
            finish(Socks5TcpRelayTermination.IDLE_TIMEOUT)
            null
        } else if (!isActive()) {
            finish(Socks5TcpRelayTermination.LOCAL_CANCEL)
            null
        } else {
            0
        }
    } catch (failure: IOException) {
        val reason = if (toInternet) Socks5TcpRelayTermination.CLIENT_RESET else Socks5TcpRelayTermination.UPSTREAM_RESET
        finish(if (client.isClosed || upstream.isClosed) Socks5TcpRelayTermination.LOCAL_CANCEL else reason)
        null
    }

    private fun forward(output: OutputStream, buffer: ByteArray, count: Int, toInternet: Boolean): Boolean {
        val reservation = byteBudget.reserve(
            peerAddress,
            destination,
            if (toInternet) Socks5TrafficDirection.TO_INTERNET else Socks5TrafficDirection.FROM_INTERNET,
            count,
        ) ?: run {
            onByteLimit()
            finish(Socks5TcpRelayTermination.BYTE_LIMIT)
            return false
        }
        try {
            val wrote = if (toInternet) {
                flowSchedulers.writeToInternet(flow, output, buffer, 0, count)
            } else {
                flowSchedulers.writeFromInternet(flow, output, buffer, 0, count)
            }
            if (!wrote) {
                finish(Socks5TcpRelayTermination.LOCAL_CANCEL)
                return false
            }
            reservation.commit()
            lastActivityNanos.set(System.nanoTime())
            return true
        } catch (failure: IOException) {
            finish(Socks5TcpRelayTermination.RELAY_FAILURE)
            return false
        } catch (failure: RuntimeException) {
            finish(Socks5TcpRelayTermination.RELAY_FAILURE)
            return false
        } finally {
            reservation.close()
        }
    }

    private fun finishDirection(target: Socket) {
        halfCloseDeadlineNanos.compareAndSet(0L, System.nanoTime() + HALF_CLOSE_TIMEOUT_NANOS)
        runCatching { target.shutdownOutput() }
    }

    private fun halfCloseExpired(): Boolean {
        val deadline = halfCloseDeadlineNanos.get()
        return deadline != 0L && System.nanoTime() >= deadline
    }

    private fun finish(termination: Socks5TcpRelayTermination) {
        if (!closed.compareAndSet(false, true)) return
        flowSchedulers.cancel(flow)
        runCatching { client.close() }
        runCatching { upstream.close() }
        runCatching { onTerminal(termination) }
        runCatching(onComplete)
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
