package com.github.darel919.hopbridge.proxy

import java.net.InetAddress
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal sealed interface DnsLookupResult {
    data class Resolved(val addresses: List<InetAddress>) : DnsLookupResult
    data object TimedOut : DnsLookupResult
    data object Failed : DnsLookupResult
}

internal class DnsLookupCoordinator private constructor() {
    private val lock = Any()
    private val inFlight = HashMap<String, Lookup>()

    fun resolve(
        host: String,
        resolver: HostAddressResolver,
        executor: ThreadPoolExecutor,
        timeoutMillis: Long,
    ): DnsLookupResult {
        val key = host.trimEnd('.').lowercase(Locale.ROOT)
        if (key.isEmpty()) return DnsLookupResult.Failed
        if (timeoutMillis <= 0L) return DnsLookupResult.TimedOut
        val lookup = synchronized(lock) {
            val current = inFlight[key]
            if (current != null && !current.future.isDone) {
                current.waiters += 1
                current
            } else {
                if (current != null) inFlight.remove(key, current)
                val future = try {
                    executor.submit<List<InetAddress>> { resolver.resolve(host) }
                } catch (failure: RuntimeException) {
                    return DnsLookupResult.Failed
                }
                Lookup(future, 1).also { inFlight[key] = it }
            }
        }
        return try {
            DnsLookupResult.Resolved(lookup.future.get(timeoutMillis, TimeUnit.MILLISECONDS))
        } catch (failure: TimeoutException) {
            DnsLookupResult.TimedOut
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            DnsLookupResult.Failed
        } catch (failure: ExecutionException) {
            DnsLookupResult.Failed
        } catch (failure: CancellationException) {
            DnsLookupResult.Failed
        } finally {
            release(key, lookup, executor)
        }
    }

    private fun release(key: String, lookup: Lookup, executor: ThreadPoolExecutor) {
        synchronized(lock) {
            lookup.waiters -= 1
            if (lookup.waiters == 0 && inFlight[key] === lookup) {
                inFlight.remove(key)
                if (!lookup.future.isDone) {
                    lookup.future.cancel(true)
                    executor.purge()
                }
            }
        }
    }

    private data class Lookup(val future: Future<List<InetAddress>>, var waiters: Int)

    companion object {
        private val generations = WeakHashMap<ThreadPoolExecutor, DnsLookupCoordinator>()

        fun forGeneration(executor: ThreadPoolExecutor): DnsLookupCoordinator = synchronized(generations) {
            generations.getOrPut(executor, ::DnsLookupCoordinator)
        }
    }
}
