package com.github.darel919.net2share.proxy

import java.io.OutputStream
import java.util.ArrayDeque
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class ProxyFlow {
    private val cancelled = AtomicBoolean(false)

    fun cancel() {
        cancelled.set(true)
    }

    fun isCancelled(): Boolean = cancelled.get()
}

internal class ProxyFlowScheduler(
    private val maxConcurrentWrites: Int,
    private val sparseIdleNanos: Long = SPARSE_IDLE_NANOS,
) {
    private val lock = ReentrantLock()
    private val states = IdentityHashMap<ProxyFlow, FlowState>()
    private val sparseWaiters = ArrayDeque<Waiter>()
    private val busyWaiters = ArrayDeque<Waiter>()
    private var activeWrites = 0
    private var sparseAdmissionsSinceBusy = 0

    init {
        require(maxConcurrentWrites > 0)
        require(sparseIdleNanos >= 0)
    }

    fun write(
        flow: ProxyFlow,
        output: OutputStream,
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size,
    ): Boolean {
        require(offset >= 0 && length >= 0 && offset <= bytes.size - length)
        if (length == 0) return true
        if (!acquire(flow)) return false
        var written = 0
        try {
            output.write(bytes, offset, length)
            output.flush()
            written = length
            return true
        } finally {
            release(flow, written)
        }
    }

    fun cancel(flow: ProxyFlow) {
        flow.cancel()
        lock.withLock {
            cancelLocked(flow)
        }
    }

    fun cancelAll() {
        lock.withLock {
            states.keys.toList().forEach { flow ->
                flow.cancel()
                cancelLocked(flow)
            }
        }
    }

    private fun acquire(flow: ProxyFlow): Boolean {
        try {
            lock.lockInterruptibly()
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
        try {
            if (flow.isCancelled()) return false
            val state = states.getOrPut(flow, ::FlowState)
            check(!state.busy && state.waiting == null && state.granted == null)
            if (activeWrites < maxConcurrentWrites && sparseWaiters.isEmpty() && busyWaiters.isEmpty()) {
                state.busy = true
                activeWrites += 1
                return true
            }
            val now = System.nanoTime()
            val sparse = state.lastWriteNanos == 0L || now - state.lastWriteNanos >= sparseIdleNanos
            val waiter = Waiter(flow, sparse, lock.newCondition())
            state.waiting = waiter
            if (sparse) sparseWaiters.addLast(waiter) else busyWaiters.addLast(waiter)
            grantWaitingWriters()
            while (!waiter.granted && !waiter.cancelled) {
                try {
                    waiter.changed.await()
                } catch (failure: InterruptedException) {
                    cancelWaiter(flow, state, waiter)
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            if (waiter.cancelled) return false
            if (flow.isCancelled()) {
                cancelGranted(flow, state, waiter)
                return false
            }
            state.granted = null
            return true
        } finally {
            lock.unlock()
        }
    }

    private fun release(flow: ProxyFlow, written: Int) {
        lock.withLock {
            val state = states[flow] ?: return
            check(state.busy)
            state.busy = false
            activeWrites -= 1
            if (written > 0) state.lastWriteNanos = System.nanoTime()
            if (flow.isCancelled()) states.remove(flow)
            grantWaitingWriters()
        }
    }

    private fun cancelLocked(flow: ProxyFlow) {
        val state = states[flow] ?: return
        state.waiting?.let { waiter ->
            removeWaiter(waiter)
            state.waiting = null
            waiter.cancelled = true
            waiter.changed.signal()
        }
        state.granted?.let { waiter ->
            state.granted = null
            state.busy = false
            activeWrites -= 1
            waiter.granted = false
            waiter.cancelled = true
            waiter.changed.signal()
        }
        if (!state.busy) states.remove(flow)
        grantWaitingWriters()
    }

    private fun cancelWaiter(flow: ProxyFlow, state: FlowState, waiter: Waiter) {
        if (waiter.granted) {
            cancelGranted(flow, state, waiter)
        } else {
            removeWaiter(waiter)
            state.waiting = null
            waiter.cancelled = true
            if (!state.busy) states.remove(flow)
            grantWaitingWriters()
        }
    }

    private fun cancelGranted(flow: ProxyFlow, state: FlowState, waiter: Waiter) {
        if (state.granted === waiter) {
            state.granted = null
            state.busy = false
            activeWrites -= 1
        }
        waiter.granted = false
        waiter.cancelled = true
        states.remove(flow)
        grantWaitingWriters()
    }

    private fun removeWaiter(waiter: Waiter) {
        if (waiter.sparse) sparseWaiters.remove(waiter) else busyWaiters.remove(waiter)
    }

    private fun grantWaitingWriters() {
        while (activeWrites < maxConcurrentWrites) {
            val waiter = nextWaiter() ?: return
            val state = states[waiter.flow]
            if (state == null || waiter.flow.isCancelled()) {
                state?.let {
                    it.waiting = null
                    if (!it.busy) states.remove(waiter.flow)
                }
                waiter.cancelled = true
                waiter.changed.signal()
                continue
            }
            state.waiting = null
            state.granted = waiter
            state.busy = true
            waiter.granted = true
            activeWrites += 1
            waiter.changed.signal()
        }
    }

    private fun nextWaiter(): Waiter? {
        if (sparseWaiters.isEmpty() && busyWaiters.isEmpty()) return null
        if (busyWaiters.isNotEmpty() && sparseAdmissionsSinceBusy >= MAX_SPARSE_BURST) {
            sparseAdmissionsSinceBusy = 0
            return busyWaiters.removeFirst()
        }
        if (sparseWaiters.isNotEmpty()) {
            if (busyWaiters.isNotEmpty()) sparseAdmissionsSinceBusy += 1 else sparseAdmissionsSinceBusy = 0
            return sparseWaiters.removeFirst()
        }
        sparseAdmissionsSinceBusy = 0
        return busyWaiters.removeFirst()
    }

    private class FlowState {
        var busy = false
        var waiting: Waiter? = null
        var granted: Waiter? = null
        var lastWriteNanos = 0L
    }

    private class Waiter(
        val flow: ProxyFlow,
        val sparse: Boolean,
        val changed: Condition,
        var granted: Boolean = false,
        var cancelled: Boolean = false,
    )

    private companion object {
        const val SPARSE_IDLE_NANOS = 100_000_000L
        const val MAX_SPARSE_BURST = 3
    }
}

internal class ProxyFlowSchedulers(maxStreams: Int) {
    private val toInternet = ProxyFlowScheduler(maxStreams / WRITER_LANE_DIVISOR)
    private val fromInternet = ProxyFlowScheduler(maxStreams / WRITER_LANE_DIVISOR)

    fun writeToInternet(flow: ProxyFlow, output: OutputStream, bytes: ByteArray, offset: Int, length: Int): Boolean =
        toInternet.write(flow, output, bytes, offset, length)

    fun writeFromInternet(flow: ProxyFlow, output: OutputStream, bytes: ByteArray, offset: Int, length: Int): Boolean =
        fromInternet.write(flow, output, bytes, offset, length)

    fun cancel(flow: ProxyFlow) {
        flow.cancel()
        toInternet.cancel(flow)
        fromInternet.cancel(flow)
    }

    fun cancelAll() {
        toInternet.cancelAll()
        fromInternet.cancelAll()
    }

    private companion object {
        const val WRITER_LANE_DIVISOR = 4
    }
}
