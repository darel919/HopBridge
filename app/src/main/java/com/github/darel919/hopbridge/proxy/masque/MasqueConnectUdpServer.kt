package com.github.darel919.hopbridge.proxy.masque

import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLServerSocket

internal class MasqueConnectUdpServer(
    private val endpoint: MasqueConnectUdpEndpoint,
    bindAddress: InetAddress,
    port: Int,
    private val onListenerFailure: () -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val listener: SSLServerSocket = try {
        endpoint.createListener(bindAddress, port, MAX_SESSIONS)
    } catch (failure: Throwable) {
        endpoint.close()
        throw failure
    }
    private val workers = ThreadPoolExecutor(
        0,
        MAX_SESSIONS,
        WORKER_IDLE_SECONDS,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        { task -> Thread(task, "hopbridge-masque-handler").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )
    private val acceptThread = Thread(::acceptConnections, "hopbridge-masque-accept").apply {
        isDaemon = true
    }
    private val started = AtomicBoolean(false)

    val localPort: Int
        get() = listener.localPort

    fun start() {
        check(!closed.get())
        if (!started.compareAndSet(false, true)) return
        try {
            acceptThread.start()
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    fun isReady(): Boolean = !closed.get() && listener.isBound && !listener.isClosed

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { listener.close() }
        endpoint.close()
        workers.shutdownNow()
        runCatching { workers.awaitTermination(WORKER_CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
    }

    private fun acceptConnections() {
        while (!closed.get()) {
            val client = try {
                listener.accept()
            } catch (failure: IOException) {
                if (!closed.get()) runCatching(onListenerFailure)
                return
            }
            if (closed.get()) {
                closeSocket(client)
                return
            }
            try {
                workers.execute { endpoint.handle(client) }
            } catch (failure: RuntimeException) {
                closeSocket(client)
            }
        }
    }

    private fun closeSocket(socket: Socket) {
        runCatching { socket.close() }
    }

    private companion object {
        const val MAX_SESSIONS = 16
        const val WORKER_IDLE_SECONDS = 30L
        const val WORKER_CLOSE_TIMEOUT_SECONDS = 2L
    }
}
