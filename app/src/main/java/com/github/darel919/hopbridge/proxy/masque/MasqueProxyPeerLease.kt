package com.github.darel919.hopbridge.proxy.masque

import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

internal class MasqueProxyPeerLease(
    override val generation: MasqueGeneration,
    override val peer: InetAddress,
    private val isPeerCurrent: () -> Boolean,
    private val onComplete: () -> Unit,
) : MasquePeerLease {
    private val closed = AtomicBoolean(false)
    private val revocationListeners = CopyOnWriteArraySet<() -> Unit>()

    override fun isActive(): Boolean = !closed.get() && runCatching(isPeerCurrent).getOrDefault(false)

    override fun onRevoked(action: () -> Unit): AutoCloseable {
        if (!isActive()) {
            runCatching(action)
            return AutoCloseable {}
        }
        revocationListeners += action
        if (!isActive() && revocationListeners.remove(action)) runCatching(action)
        return AutoCloseable { revocationListeners -= action }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching(onComplete)
        revocationListeners.toList().forEach { action -> runCatching(action) }
        revocationListeners.clear()
    }
}
