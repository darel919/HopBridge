package com.github.darel919.net2share.proxy

import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyFlowSchedulerTest {
    @Test
    fun blockedSocketWriteLeavesOtherWriterLaneAvailable() {
        val scheduler = ProxyFlowScheduler(maxConcurrentWrites = 2)
        val events = CopyOnWriteArrayList<String>()
        val blockerEntered = CountDownLatch(1)
        val releaseBlocker = CountDownLatch(1)
        val blockedWrite = startWrite(
            scheduler,
            ProxyFlow(),
            "blocked",
            events,
            blockerEntered,
            releaseBlocker,
        )
        assertTrue(blockerEntered.await(2, TimeUnit.SECONDS))

        try {
            startWrite(scheduler, ProxyFlow(), "available", events).awaitSuccess()
        } finally {
            releaseBlocker.countDown()
        }
        blockedWrite.awaitSuccess()

        assertEquals(listOf("available", "blocked"), events.toList())
    }

    @Test
    fun sparseFlowsArePreferredAndBusyFlowAdvancesAfterThreeSparseAdmissions() {
        val scheduler = ProxyFlowScheduler(maxConcurrentWrites = 1, sparseIdleNanos = Long.MAX_VALUE)
        val events = CopyOnWriteArrayList<String>()
        val busyFlow = ProxyFlow()
        val blockerEntered = CountDownLatch(1)
        val releaseBlocker = CountDownLatch(1)

        val firstBusyWrite = startWrite(scheduler, busyFlow, "busy-1", events)
        firstBusyWrite.awaitSuccess()
        val blockingWrite = startWrite(
            scheduler,
            ProxyFlow(),
            "blocker",
            events,
            blockerEntered,
            releaseBlocker,
        )
        assertTrue(blockerEntered.await(2, TimeUnit.SECONDS))
        val waitingBusyWrite = startWrite(scheduler, busyFlow, "busy-3", events)
        awaitWaiting(waitingBusyWrite.thread)
        val sparseWrites = listOf("sparse-1", "sparse-2", "sparse-3", "sparse-4").map { label ->
            startWrite(scheduler, ProxyFlow(), label, events).also { awaitWaiting(it.thread) }
        }

        try {
            releaseBlocker.countDown()
            blockingWrite.awaitSuccess()
            waitingBusyWrite.awaitSuccess()
            sparseWrites.forEach(WriteCall::awaitSuccess)
        } finally {
            releaseBlocker.countDown()
        }

        assertEquals(
            listOf("busy-1", "blocker", "sparse-1", "sparse-2", "sparse-3", "busy-3", "sparse-4"),
            events.toList(),
        )
    }

    @Test
    fun cancellationRemovesOneWaitingFlowAndReleasesItsWaiter() {
        val scheduler = ProxyFlowScheduler(maxConcurrentWrites = 1)
        val events = CopyOnWriteArrayList<String>()
        val blockerEntered = CountDownLatch(1)
        val releaseBlocker = CountDownLatch(1)
        val activeWrite = startWrite(
            scheduler,
            ProxyFlow(),
            "active",
            events,
            blockerEntered,
            releaseBlocker,
        )
        assertTrue(blockerEntered.await(2, TimeUnit.SECONDS))
        val cancelledFlow = ProxyFlow()
        val cancelledWrite = startWrite(scheduler, cancelledFlow, "cancelled", events)
        awaitWaiting(cancelledWrite.thread)

        scheduler.cancel(cancelledFlow)
        cancelledWrite.awaitCompletion()
        releaseBlocker.countDown()
        activeWrite.awaitSuccess()

        val nextWrite = startWrite(scheduler, ProxyFlow(), "next", events)
        nextWrite.awaitSuccess()

        assertFalse(cancelledWrite.result.get() ?: true)
        assertEquals(listOf("active", "next"), events.toList())
    }

    @Test
    fun cancelAllWakesQueuedWritersAndLeavesSchedulerReusable() {
        val scheduler = ProxyFlowScheduler(maxConcurrentWrites = 1)
        val events = CopyOnWriteArrayList<String>()
        val blockerEntered = CountDownLatch(1)
        val releaseBlocker = CountDownLatch(1)
        val activeWrite = startWrite(
            scheduler,
            ProxyFlow(),
            "active",
            events,
            blockerEntered,
            releaseBlocker,
        )
        assertTrue(blockerEntered.await(2, TimeUnit.SECONDS))
        val queuedWrite = startWrite(scheduler, ProxyFlow(), "queued", events)
        awaitWaiting(queuedWrite.thread)

        try {
            scheduler.cancelAll()
            queuedWrite.awaitCompletion()
            releaseBlocker.countDown()
            activeWrite.awaitCompletion()
            val nextWrite = startWrite(scheduler, ProxyFlow(), "next", events)
            nextWrite.awaitSuccess()

            assertFalse(queuedWrite.result.get() ?: true)
            assertEquals(listOf("active", "next"), events.toList())
        } finally {
            releaseBlocker.countDown()
        }
    }

    private fun startWrite(
        scheduler: ProxyFlowScheduler,
        flow: ProxyFlow,
        label: String,
        events: MutableList<String>,
        entered: CountDownLatch? = null,
        release: CountDownLatch? = null,
    ): WriteCall {
        val result = AtomicReference<Boolean?>()
        val failure = AtomicReference<Throwable?>()
        val thread = Thread {
            try {
                result.set(
                    scheduler.write(
                        flow,
                        RecordingOutput(label, events, entered, release),
                        label.toByteArray(),
                    ),
                )
            } catch (caught: Throwable) {
                failure.set(caught)
            }
        }
        thread.start()
        return WriteCall(thread, result, failure)
    }

    private fun awaitWaiting(thread: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (thread.state != Thread.State.WAITING && System.nanoTime() < deadline) Thread.sleep(1)
        assertEquals(Thread.State.WAITING, thread.state)
    }

    private class WriteCall(
        val thread: Thread,
        val result: AtomicReference<Boolean?>,
        private val failure: AtomicReference<Throwable?>,
    ) {
        fun awaitSuccess() {
            awaitCompletion()
            assertTrue(result.get() == true)
        }

        fun awaitCompletion() {
            thread.join(TimeUnit.SECONDS.toMillis(2))
            assertFalse(thread.isAlive)
            failure.get()?.let { throw AssertionError(it) }
        }
    }

    private class RecordingOutput(
        private val label: String,
        private val events: MutableList<String>,
        private val entered: CountDownLatch?,
        private val release: CountDownLatch?,
    ) : OutputStream() {
        override fun write(value: Int) = Unit

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            entered?.countDown()
            if (release != null && !release.await(2, TimeUnit.SECONDS)) {
                throw IOException("Timed out waiting to release the test writer")
            }
            events += label
        }
    }
}
