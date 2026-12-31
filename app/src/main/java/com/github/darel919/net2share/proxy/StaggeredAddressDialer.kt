package com.github.darel919.net2share.proxy

import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Future
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal data class AddressDialResult(val socket: Socket?, val timedOut: Boolean)

internal class StaggeredAddressDialer(
    private val dialer: NumericAddressDialer,
    private val executor: ThreadPoolExecutor,
    private val staggerMillis: Long = DEFAULT_STAGGER_MILLIS,
) {
    init {
        require(staggerMillis >= 0L)
    }

    fun connect(
        candidates: List<InetAddress>,
        port: Int,
        timeoutMillis: Int,
        isCancelled: () -> Boolean,
        registerSocket: (Socket) -> Boolean,
        releaseSocket: (Socket) -> Unit,
    ): AddressDialResult {
        if (candidates.isEmpty()) return AddressDialResult(null, false)
        if (timeoutMillis <= 0) return AddressDialResult(null, true)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis.toLong())
        val completions = ExecutorCompletionService<AttemptResult>(executor)
        var timedOut = false
        for (pairStart in candidates.indices step MAX_CONCURRENT_ATTEMPTS) {
            val active = LinkedHashMap<Future<AttemptResult>, Attempt>()
            val pairEnd = minOf(pairStart + MAX_CONCURRENT_ATTEMPTS, candidates.size)
            var nextCandidate = pairStart
            var startedCount = 0
            var staggerDeadline = 0L
            while (nextCandidate < pairEnd || active.isNotEmpty()) {
                if (isCancelled()) {
                    cancel(active.values)
                    return AddressDialResult(null, false)
                }
                val remainingNanos = deadline - System.nanoTime()
                if (remainingNanos <= 0L) {
                    cancel(active.values)
                    return AddressDialResult(null, true)
                }
                val shouldStart = active.isEmpty() ||
                    (startedCount == 1 && nextCandidate < pairEnd && System.nanoTime() >= staggerDeadline)
                if (shouldStart && nextCandidate < pairEnd) {
                    val attempt = Attempt(candidates[nextCandidate], port, registerSocket, releaseSocket)
                    nextCandidate += 1
                    val future = submit(completions, attempt, remainingMillis(remainingNanos))
                    if (future != null) {
                        active[future] = attempt
                        startedCount += 1
                        if (startedCount == 1) {
                            staggerDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(staggerMillis)
                        }
                    }
                    continue
                }
                val untilNextAction = if (startedCount == 1 && nextCandidate < pairEnd) {
                    minOf(remainingNanos, maxOf(0L, staggerDeadline - System.nanoTime()))
                } else {
                    remainingNanos
                }
                val completed = try {
                    completions.poll(untilNextAction, TimeUnit.NANOSECONDS)
                } catch (failure: InterruptedException) {
                    Thread.currentThread().interrupt()
                    cancel(active.values)
                    return AddressDialResult(null, false)
                } ?: continue
                val attempt = active.remove(completed) ?: continue
                val result = resultOf(completed)
                if (result is AttemptResult.Connected && !isCancelled() && attempt.promote(result.socket)) {
                    cancel(active.values)
                    return AddressDialResult(result.socket, false)
                }
                if (result is AttemptResult.Failed && result.timedOut) timedOut = true
                attempt.cancel()
            }
        }
        return AddressDialResult(null, timedOut)
    }

    private fun submit(
        completions: ExecutorCompletionService<AttemptResult>,
        attempt: Attempt,
        timeoutMillis: Int,
    ): Future<AttemptResult>? = try {
        completions.submit<AttemptResult> { attempt.run(timeoutMillis) }.also(attempt::attach)
    } catch (failure: RuntimeException) {
        attempt.cancel()
        null
    }

    private fun resultOf(future: Future<AttemptResult>): AttemptResult = try {
        future.get()
    } catch (failure: CancellationException) {
        AttemptResult.Failed(false)
    } catch (failure: InterruptedException) {
        Thread.currentThread().interrupt()
        AttemptResult.Failed(false)
    } catch (failure: Exception) {
        AttemptResult.Failed(false)
    }

    private fun cancel(attempts: Collection<Attempt>) {
        attempts.forEach(Attempt::cancel)
    }

    private fun remainingMillis(nanos: Long): Int =
        ((nanos + 999_999L) / 1_000_000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    private inner class Attempt(
        private val address: InetAddress,
        private val port: Int,
        private val registerSocket: (Socket) -> Boolean,
        private val releaseSocket: (Socket) -> Unit,
    ) {
        private val lock = Any()
        private var socket: Socket? = null
        private var future: Future<AttemptResult>? = null
        private var cancelled = false
        private var retained = false
        private var registered = false
        private var releasedSocket: Socket? = null

        fun attach(task: Future<AttemptResult>) {
            synchronized(lock) {
                future = task
                if (cancelled) task.cancel(true)
            }
        }

        fun run(timeoutMillis: Int): AttemptResult = try {
            val connected = dialer.connect(address, port, timeoutMillis, ::track)
            if (isTracked(connected)) {
                AttemptResult.Connected(connected)
            } else {
                release(connected)
                AttemptResult.Failed(false)
            }
        } catch (failure: SocketTimeoutException) {
            releaseTracked()
            AttemptResult.Failed(true)
        } catch (failure: IOException) {
            releaseTracked()
            AttemptResult.Failed(false)
        } catch (failure: RuntimeException) {
            releaseTracked()
            AttemptResult.Failed(false)
        }

        fun promote(connected: Socket): Boolean = synchronized(lock) {
            if (cancelled || socket !== connected) {
                false
            } else {
                retained = true
                true
            }
        }

        fun cancel() {
            val socketToRelease = synchronized(lock) {
                if (retained) return
                cancelled = true
                socket.also { socket = null }
            }
            future?.cancel(true)
            socketToRelease?.let(::release)
        }

        private fun track(created: Socket): Boolean {
            val tracked = synchronized(lock) {
                if (cancelled) false else {
                    socket = created
                    true
                }
            }
            if (!tracked) {
                release(created)
                return false
            }
            val accepted = runCatching { registerSocket(created) }.getOrDefault(false)
            val retained = synchronized(lock) {
                if (accepted && !cancelled && socket === created) {
                    registered = true
                    true
                } else {
                    if (socket === created) socket = null
                    false
                }
            }
            if (!retained) release(created)
            return retained
        }

        private fun isTracked(connected: Socket): Boolean = synchronized(lock) {
            !cancelled && registered && socket === connected
        }

        private fun releaseTracked() {
            val socketToRelease = synchronized(lock) {
                registered = false
                socket.also { socket = null }
            }
            socketToRelease?.let(::release)
        }

        private fun release(socket: Socket) {
            val firstRelease = synchronized(lock) {
                if (releasedSocket === socket) {
                    false
                } else {
                    releasedSocket = socket
                    true
                }
            }
            if (firstRelease) runCatching { releaseSocket(socket) }
        }
    }

    private sealed interface AttemptResult {
        data class Connected(val socket: Socket) : AttemptResult
        data class Failed(val timedOut: Boolean) : AttemptResult
    }

    private companion object {
        const val MAX_CONCURRENT_ATTEMPTS = 2
        const val DEFAULT_STAGGER_MILLIS = 250L
    }
}
