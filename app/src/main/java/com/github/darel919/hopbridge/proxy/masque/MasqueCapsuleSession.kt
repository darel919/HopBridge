package com.github.darel919.hopbridge.proxy.masque

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

internal class MasqueCapsuleSession(
    private val input: InputStream,
    private val output: OutputStream,
    private val closeConnection: () -> Unit,
    private val datagram: MasqueConnectedDatagram,
    private val route: MasqueRoute,
    private val peerLease: MasquePeerLease,
    private val limits: MasqueTrafficLimits,
    private val generation: MasqueGeneration,
    private val onComplete: () -> Unit = {},
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    @Volatile private var responseThread: Thread? = null

    fun run() {
        try {
            check(datagram.target.generation == generation)
            check(peerLease.generation == generation)
            check(route.generation == generation)
            check(limits.generation == generation)
            responseThread = Thread(::forwardNetworkDatagrams, "hopbridge-masque-udp-${generation.value}").apply {
                isDaemon = true
                start()
            }
            while (isAvailable()) {
                when (val next = MasqueCapsuleCodec.readNext(input)) {
                    MasqueCapsuleRead.End -> break
                    MasqueCapsuleRead.Ignored -> Unit
                    is MasqueCapsuleRead.Datagram -> if (!forwardClientDatagram(next.payload)) break
                }
            }
        } catch (failure: IOException) {
            Unit
        } finally {
            close()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { datagram.close() }
        runCatching { peerLease.close() }
        runCatching(closeConnection)
        responseThread?.takeIf { it !== Thread.currentThread() }?.interrupt()
        runCatching(onComplete)
    }

    private fun forwardClientDatagram(payload: ByteArray): Boolean {
        if (!isAvailable()) return false
        val reservation = if (payload.isEmpty()) null else limits.reserve(
            peerLease.peer,
            datagram.target,
            MasqueDirection.CLIENT_TO_NETWORK,
            payload.size,
        )
        if (payload.isNotEmpty() && reservation == null) return false
        try {
            if (!isAvailable()) return false
            datagram.send(payload)
            reservation?.commit()
            return true
        } catch (failure: IOException) {
            return false
        } finally {
            reservation?.close()
        }
    }

    private fun forwardNetworkDatagrams() {
        try {
            while (isAvailable()) {
                val payload = datagram.receive() ?: break
                if (payload.size > MasqueCapsuleCodec.MAX_UDP_PAYLOAD_BYTES) continue
                val reservation = if (payload.isEmpty()) null else limits.reserve(
                    peerLease.peer,
                    datagram.target,
                    MasqueDirection.NETWORK_TO_CLIENT,
                    payload.size,
                )
                if (payload.isNotEmpty() && reservation == null) break
                try {
                    if (!isAvailable()) break
                    output.write(MasqueCapsuleCodec.encodeDatagram(payload))
                    output.flush()
                    reservation?.commit()
                } finally {
                    reservation?.close()
                }
            }
        } catch (failure: IOException) {
            Unit
        } catch (failure: RuntimeException) {
            Unit
        } finally {
            close()
        }
    }

    private fun isAvailable(): Boolean = !closed.get() &&
        runCatching { route.isCurrent() && peerLease.isActive() && limits.isTrafficAllowed() }.getOrDefault(false)
}
