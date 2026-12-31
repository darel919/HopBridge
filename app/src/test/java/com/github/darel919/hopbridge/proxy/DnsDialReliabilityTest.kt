package com.github.darel919.hopbridge.proxy

import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsDialReliabilityTest {
    @Test
    fun a56MixedPublicAndForbiddenAnswersAreBlockedTogether() {
        val executor = dnsPool()
        try {
            val resolver = VettedDestinationResolver(
                resolver = HostAddressResolver {
                    listOf(InetAddress.getByName("8.8.8.8"), InetAddress.getByName("192.168.1.4"))
                },
                dnsPool = executor,
                localAddresses = emptySet(),
            )

            assertEquals(DestinationResolution.Blocked, resolver.resolve("mixed.example"))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun a57LookupsCoalesceOnlyInsideOneExecutorGeneration() {
        val firstGeneration = dnsPool(2)
        val secondGeneration = dnsPool()
        val resolveCount = AtomicInteger()
        val lookupEntered = CountDownLatch(1)
        val finishLookup = CountDownLatch(1)
        val resolver = HostAddressResolver {
            resolveCount.incrementAndGet()
            lookupEntered.countDown()
            finishLookup.await(10, TimeUnit.SECONDS)
            listOf(InetAddress.getByName("8.8.8.8"))
        }
        val firstResult = AtomicReference<DnsLookupResult?>()
        val secondResult = AtomicReference<DnsLookupResult?>()
        val coordinator = DnsLookupCoordinator.forGeneration(firstGeneration)
        val first = Thread { firstResult.set(coordinator.resolve("example.com", resolver, firstGeneration, 5_000)) }
        val second = Thread { secondResult.set(coordinator.resolve("example.com", resolver, firstGeneration, 5_000)) }
        try {
            first.start()
            assertTrue(lookupEntered.await(2, TimeUnit.SECONDS))
            second.start()
            awaitWaiting(second)
            finishLookup.countDown()
            first.join(2_000)
            second.join(2_000)

            assertFalse(first.isAlive)
            assertFalse(second.isAlive)
            assertEquals(1, resolveCount.get())
            assertTrue(firstResult.get() is DnsLookupResult.Resolved)
            assertTrue(secondResult.get() is DnsLookupResult.Resolved)
            assertTrue(DnsLookupCoordinator.forGeneration(secondGeneration)
                .resolve("example.com", resolver, secondGeneration, 5_000) is DnsLookupResult.Resolved)
            assertEquals(2, resolveCount.get())
        } finally {
            finishLookup.countDown()
            firstGeneration.shutdownNow()
            secondGeneration.shutdownNow()
        }
    }

    @Test
    fun a58SecondCandidateStartsAfterTheStaggerAndWinsWhileFirstIsPending() {
        val executor = dialPool()
        val firstAddress = InetAddress.getByName("8.8.8.8")
        val secondAddress = InetAddress.getByName("1.1.1.1")
        val firstSocket = AtomicReference<Socket?>()
        val secondSocket = AtomicReference<Socket?>()
        val firstStartedAt = AtomicLong()
        val secondStartedAt = AtomicLong()
        val secondStarted = CountDownLatch(1)
        val dialer = NumericAddressDialer { address, _, _, onSocketCreated ->
            val socket = Socket()
            if (address.address.contentEquals(firstAddress.address)) {
                firstStartedAt.set(System.nanoTime())
                firstSocket.set(socket)
                if (!onSocketCreated(socket)) throw SocketException("Canceled")
                try {
                    CountDownLatch(1).await(2, TimeUnit.SECONDS)
                } catch (failure: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw SocketException("Canceled")
                }
                throw SocketException("First candidate failed")
            }
            secondStartedAt.set(System.nanoTime())
            secondSocket.set(socket)
            if (!onSocketCreated(socket)) throw SocketException("Canceled")
            secondStarted.countDown()
            socket
        }
        val staggered = StaggeredAddressDialer(dialer, executor, staggerMillis = 50)
        try {
            val result = staggered.connect(
                candidates = listOf(firstAddress, secondAddress),
                port = 443,
                timeoutMillis = 2_000,
                isCancelled = { false },
                registerSocket = { true },
                releaseSocket = Socket::close,
            )

            assertTrue(secondStarted.await(1, TimeUnit.SECONDS))
            assertTrue(secondStartedAt.get() - firstStartedAt.get() >= TimeUnit.MILLISECONDS.toNanos(40))
            assertTrue(result.socket === secondSocket.get())
            assertTrue(firstSocket.get()?.isClosed == true)
            assertFalse(result.timedOut)
        } finally {
            secondSocket.get()?.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun a59DialerKeepsAtMostTwoCandidatesActiveBeforeAdvancing() {
        val executor = dialPool()
        val addresses = listOf("8.8.8.8", "1.1.1.1", "9.9.9.9").map(InetAddress::getByName)
        val started = AtomicInteger()
        val active = AtomicInteger()
        val maximumActive = AtomicInteger()
        val firstPairStarted = CountDownLatch(2)
        val finishFirstPair = CountDownLatch(1)
        val thirdStarted = CountDownLatch(1)
        val thirdSocket = AtomicReference<Socket?>()
        val dialer = NumericAddressDialer { address, _, _, onSocketCreated ->
            val socket = Socket()
            started.incrementAndGet()
            if (address.address.contentEquals(addresses[2].address)) {
                thirdStarted.countDown()
                thirdSocket.set(socket)
                if (!onSocketCreated(socket)) throw SocketException("Canceled")
                socket
            } else {
                val current = active.incrementAndGet()
                maximumActive.updateAndGet { previous -> maxOf(previous, current) }
                firstPairStarted.countDown()
                if (!onSocketCreated(socket)) throw SocketException("Canceled")
                try {
                    finishFirstPair.await(2, TimeUnit.SECONDS)
                } catch (failure: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw SocketException("Canceled")
                } finally {
                    active.decrementAndGet()
                }
                throw SocketException("Candidate failed")
            }
        }
        val staggered = StaggeredAddressDialer(dialer, executor, staggerMillis = 20)
        val result = AtomicReference<AddressDialResult?>()
        val worker = Thread {
            result.set(
                staggered.connect(
                    candidates = addresses,
                    port = 443,
                    timeoutMillis = 2_000,
                    isCancelled = { false },
                    registerSocket = { true },
                    releaseSocket = Socket::close,
                ),
            )
        }
        try {
            worker.start()
            assertTrue(firstPairStarted.await(1, TimeUnit.SECONDS))
            assertFalse(thirdStarted.await(75, TimeUnit.MILLISECONDS))
            assertEquals(2, started.get())
            assertEquals(2, maximumActive.get())
            finishFirstPair.countDown()
            worker.join(2_000)

            assertFalse(worker.isAlive)
            assertTrue(thirdStarted.await(1, TimeUnit.SECONDS))
            assertTrue(result.get()?.socket === thirdSocket.get())
            assertEquals(2, maximumActive.get())
        } finally {
            finishFirstPair.countDown()
            thirdSocket.get()?.close()
            executor.shutdownNow()
        }
    }

    private fun dnsPool(workers: Int = 1): ThreadPoolExecutor = ThreadPoolExecutor(
        workers,
        workers,
        0,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(8),
    )

    private fun dialPool(): ThreadPoolExecutor = ThreadPoolExecutor(
        0,
        2,
        30,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        daemonThreadFactory(),
        ThreadPoolExecutor.AbortPolicy(),
    )

    private fun awaitWaiting(thread: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (thread.state !in setOf(Thread.State.WAITING, Thread.State.TIMED_WAITING) &&
            System.nanoTime() < deadline
        ) Thread.yield()
        assertTrue(thread.state in setOf(Thread.State.WAITING, Thread.State.TIMED_WAITING))
    }

    private fun daemonThreadFactory(): ThreadFactory = ThreadFactory { task ->
        Thread(task, "dns-dial-test").apply { isDaemon = true }
    }
}
