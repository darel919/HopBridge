package com.github.darel919.net2share.proxy.datagram

import com.github.darel919.net2share.proxy.DestinationAddressPolicy
import com.github.darel919.net2share.proxy.socks.Socks5Address
import com.github.darel919.net2share.proxy.socks.Socks5ByteBudget
import com.github.darel919.net2share.proxy.socks.Socks5Endpoint
import com.github.darel919.net2share.proxy.socks.Socks5TrafficDirection
import com.github.darel919.net2share.proxy.socks.Socks5UdpDatagram
import com.github.darel919.net2share.proxy.socks.Socks5WireCodec
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.util.ArrayDeque
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal enum class Socks5DatagramDropReason(val diagnosticCategory: String) {
    INVALID_SOURCE("udp_wrong_peer"),
    INVALID_PACKET("udp_invalid_packet"),
    FRAGMENT_UNSUPPORTED("udp_fragment_unsupported"),
    RATE_LIMIT("udp_rate_limited"),
    DESTINATION_DENIED("udp_destination_denied"),
    DNS_FAILED("udp_dns_failed"),
    RESOLVER_CAPACITY("udp_resolver_capacity_rejected"),
    ASSOCIATION_CAPACITY("udp_association_capacity_rejected"),
    MAPPING_CAPACITY("udp_mapping_capacity_rejected"),
    PENDING_LIMIT("udp_pending_limit_dropped"),
    UPSTREAM_FAILURE("udp_upstream_failure"),
    RESPONSE_TOO_LARGE("udp_response_too_large"),
    CLIENT_SEND_FAILURE("udp_client_send_failure"),
}

internal class Socks5DatagramAssociation internal constructor(
    internal val id: Long,
    internal val channel: DatagramChannel,
    internal val peerAddress: InetAddress,
    internal val requestedClientPort: Int,
    internal val isActive: () -> Boolean,
    private val engine: Socks5DatagramEngine,
) : AutoCloseable {
    private val closing = AtomicBoolean(false)
    private val slotReleased = AtomicBoolean(false)
    internal val toInternetRate = Socks5PacketBucket(MAX_PACKETS_PER_SECOND, PACKET_BURST)
    internal val fromInternetRate = Socks5PacketBucket(MAX_PACKETS_PER_SECOND, PACKET_BURST)
    internal var learnedClientPort: Int? = requestedClientPort.takeIf { it != 0 }
    internal val endpoint: InetSocketAddress
        get() = channel.localAddress as InetSocketAddress
    internal val isClosing: Boolean
        get() = closing.get()

    override fun close() {
        if (closing.compareAndSet(false, true)) engine.closeAssociation(this)
    }

    internal fun markClosing() {
        closing.set(true)
    }

    internal fun releaseSlot(): Boolean = slotReleased.compareAndSet(false, true)

    private companion object {
        const val MAX_PACKETS_PER_SECOND = 512
        const val PACKET_BURST = 128
    }
}

internal class Socks5DatagramEngine(
    private val bindAddress: InetAddress,
    private val localAddresses: Set<InetAddress>,
    private val route: Socks5DatagramRoute,
    private val destinationPolicy: Socks5UdpDestinationPolicy,
    private val byteBudget: Socks5ByteBudget,
    private val onByteLimit: () -> Unit,
    private val onDrop: (Socks5DatagramDropReason) -> Unit,
    private val onEvent: (String) -> Unit = {},
    private val nowNanos: () -> Long = System::nanoTime,
    private val maxAssociations: Int = MAX_ASSOCIATIONS,
    private val maxMappings: Int = MAX_REMOTE_MAPPINGS,
    private val maxPendingBytes: Int = MAX_PENDING_BYTES,
    private val mappingIdleNanos: Long = MAPPING_IDLE_NANOS,
) : AutoCloseable {
    private val selector = Selector.open()
    private val commands = ConcurrentLinkedQueue<() -> Unit>()
    private val associations = java.util.concurrent.ConcurrentHashMap<Long, Socks5DatagramAssociation>()
    private val mappingSlots = java.util.concurrent.ConcurrentHashMap<MappingKey, Mapping>()
    private val associationSlots = Semaphore(maxAssociations)
    private val nextAssociationId = AtomicLong(0L)
    private val closed = AtomicBoolean(false)
    private val resolver = ThreadPoolExecutor(
        DNS_WORKERS,
        DNS_WORKERS,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(DNS_QUEUE_CAPACITY),
        namedThreadFactory("net2share-socks5-dns"),
        ThreadPoolExecutor.AbortPolicy(),
    )
    private val receiveBuffer = ByteBuffer.allocate(MAX_RECEIVE_BYTES)
    private var pendingBytes = 0
    private val eventThread: Thread

    init {
        require(!bindAddress.isAnyLocalAddress)
        require(maxAssociations > 0)
        require(maxMappings > 0)
        require(maxPendingBytes > 0)
        require(mappingIdleNanos > 0L)
        eventThread = Thread(::runLoop, "net2share-socks5-datagram").apply {
            isDaemon = true
            start()
        }
    }

    val activeAssociationCount: Int
        get() = associations.size

    internal val guestBindAddress: InetAddress
        get() = bindAddress

    fun createAssociation(
        peerAddress: InetAddress,
        requestedClientPort: Int,
        isActive: () -> Boolean,
    ): Socks5DatagramAssociation? {
        require(requestedClientPort in 0..65535)
        if (closed.get() || !associationSlots.tryAcquire()) {
            recordDrop(Socks5DatagramDropReason.ASSOCIATION_CAPACITY)
            return null
        }
        val opened = try {
            DatagramChannel.open()
        } catch (failure: Exception) {
            associationSlots.release()
            recordDrop(Socks5DatagramDropReason.UPSTREAM_FAILURE)
            return null
        }
        val channel = try {
            opened.configureBlocking(false)
            opened.bind(InetSocketAddress(bindAddress, 0))
            opened
        } catch (failure: Exception) {
            runCatching { opened.close() }
            associationSlots.release()
            recordDrop(Socks5DatagramDropReason.UPSTREAM_FAILURE)
            return null
        }
        val association = Socks5DatagramAssociation(
            id = nextAssociationId.incrementAndGet(),
            channel = channel,
            peerAddress = peerAddress,
            requestedClientPort = requestedClientPort,
            isActive = isActive,
            engine = this,
        )
        val registered = CompletableFuture<Boolean>()
        if (!post {
                try {
                    channel.register(selector, SelectionKey.OP_READ, association)
                    associations[association.id] = association
                    registered.complete(true)
                } catch (failure: Exception) {
                    registered.complete(false)
                    closeAssociationNow(association)
                }
            }
        ) {
            closeAssociationNow(association)
            return null
        }
        val ready = runCatching { registered.get(ASSOCIATION_REGISTER_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS) }
            .getOrDefault(false)
        if (!ready) {
            association.close()
            return null
        }
        return association
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        selector.wakeup()
        runCatching { eventThread.join(ENGINE_CLOSE_TIMEOUT_MILLIS) }
        resolver.shutdownNow()
    }

    internal fun closeAssociation(association: Socks5DatagramAssociation) {
        if (!post { closeAssociationNow(association) }) closeAssociationNow(association)
    }

    private fun runLoop() {
        try {
            while (!closed.get()) {
                runCommands()
                selector.select(SELECT_TIMEOUT_MILLIS)
                runCommands()
                val now = nowNanos()
                runCatching { processSelectedKeys(now) }.onFailure { emitEvent("udp_engine_failure") }
                runCatching { expireState(now) }.onFailure { emitEvent("udp_engine_failure") }
            }
        } catch (failure: Exception) {
            if (!closed.get()) emitEvent("udp_engine_failure")
        } finally {
            associations.values.toList().forEach(::closeAssociationNow)
            mappingSlots.values.toList().forEach(::removeMapping)
            runCatching { selector.close() }
        }
    }

    private fun runCommands() {
        while (true) {
            val command = commands.poll() ?: return
            runCatching(command).onFailure { emitEvent("udp_engine_command_failure") }
        }
    }

    private fun processSelectedKeys(now: Long) {
        val selected = selector.selectedKeys().iterator()
        while (selected.hasNext()) {
            val key = selected.next()
            selected.remove()
            if (!key.isValid || !key.isReadable) continue
            when (val attachment = key.attachment()) {
                is Socks5DatagramAssociation -> readClientPacket(attachment, now)
                is Mapping -> readUpstreamPacket(attachment, now)
            }
        }
    }

    private fun readClientPacket(association: Socks5DatagramAssociation, now: Long) {
        repeat(MAX_READS_PER_KEY) {
            if (!associationIsActive(association)) return
            receiveBuffer.clear()
            val source = runCatching { association.channel.receive(receiveBuffer) }.getOrNull() ?: return
            val sender = source as? InetSocketAddress ?: run {
                recordDrop(Socks5DatagramDropReason.INVALID_SOURCE)
                return@repeat
            }
            val packetSize = receiveBuffer.position()
            val packet = ByteArray(packetSize)
            receiveBuffer.flip()
            receiveBuffer.get(packet)
            if (!acceptsClient(association, sender)) {
                recordDrop(Socks5DatagramDropReason.INVALID_SOURCE)
            } else if (!association.toInternetRate.take(now)) {
                recordDrop(Socks5DatagramDropReason.RATE_LIMIT)
            } else {
                handleClientPacket(association, packet, now)
            }
        }
    }

    private fun handleClientPacket(association: Socks5DatagramAssociation, packet: ByteArray, now: Long) {
        val decoded = Socks5WireCodec.decodeUdpDatagram(packet)
        if (decoded is com.github.darel919.net2share.proxy.socks.Socks5DecodeResult.Rejected) {
            val reason = if (decoded.error.name == "FRAGMENT_UNSUPPORTED") {
                Socks5DatagramDropReason.FRAGMENT_UNSUPPORTED
            } else {
                Socks5DatagramDropReason.INVALID_PACKET
            }
            recordDrop(reason)
            return
        }
        val datagram = (decoded as com.github.darel919.net2share.proxy.socks.Socks5DecodeResult.Decoded).value
        if (datagram.destination.port == 0 || !destinationPolicy.allows(datagram.destination)) {
            recordDrop(Socks5DatagramDropReason.DESTINATION_DENIED)
            return
        }
        val key = MappingKey(association.id, targetKey(datagram.destination))
        val mapping = mappingSlots[key] ?: createMapping(association, key, datagram.destination, now) ?: return
        mapping.lastActivityNanos = now
        if (mapping.channel != null) {
            forwardToInternet(mapping, datagram.payload)
        } else {
            queuePending(mapping, datagram.payload)
        }
    }

    private fun createMapping(
        association: Socks5DatagramAssociation,
        key: MappingKey,
        destination: Socks5Endpoint,
        now: Long,
    ): Mapping? {
        if (mappingSlots.size >= maxMappings) {
            recordDrop(Socks5DatagramDropReason.MAPPING_CAPACITY)
            return null
        }
        val mapping = Mapping(key, association, destination, now)
        mappingSlots[key] = mapping
        when (val address = destination.address) {
            is Socks5Address.Ip -> {
                if (!isPublicDestination(address.value)) {
                    removeMapping(mapping)
                    recordDrop(Socks5DatagramDropReason.DESTINATION_DENIED)
                    return null
                }
                if (!connectMapping(mapping, address.value)) return null
            }
            is Socks5Address.Domain -> {
                if (!isValidDomain(address.value)) {
                    removeMapping(mapping)
                    recordDrop(Socks5DatagramDropReason.DESTINATION_DENIED)
                    return null
                }
                resolveMapping(mapping, address.value, now)
            }
        }
        return mapping
    }

    private fun resolveMapping(mapping: Mapping, host: String, now: Long) {
        mapping.resolving = true
        mapping.resolutionDeadlineNanos = now + DNS_TIMEOUT_NANOS
        try {
            resolver.execute {
                val result = runCatching { route.resolve(host) }
                post { finishResolution(mapping, result) }
            }
        } catch (failure: RejectedExecutionException) {
            removeMapping(mapping)
            recordDrop(Socks5DatagramDropReason.RESOLVER_CAPACITY)
        }
    }

    private fun finishResolution(mapping: Mapping, result: Result<List<InetAddress>>) {
        if (mappingSlots[mapping.key] !== mapping || !associationIsActive(mapping.association)) return
        mapping.resolving = false
        val addresses = result.getOrNull()?.distinctBy { it.hostAddress }
        if (addresses == null || addresses.isEmpty() || addresses.size > MAX_DNS_ADDRESSES) {
            removeMapping(mapping)
            recordDrop(Socks5DatagramDropReason.DNS_FAILED)
            return
        }
        if (addresses.any { !isPublicDestination(it) }) {
            removeMapping(mapping)
            recordDrop(Socks5DatagramDropReason.DESTINATION_DENIED)
            return
        }
        if (!connectMapping(mapping, addresses.first())) return
        while (mapping.pending.isNotEmpty() && mappingSlots[mapping.key] === mapping) {
            val pending = mapping.pending.removeFirst()
            pendingBytes -= pending.chargeBytes
            forwardToInternet(mapping, pending.payload)
        }
    }

    private fun connectMapping(mapping: Mapping, address: InetAddress): Boolean {
        val remote = InetSocketAddress(address, mapping.destination.port)
        val channel = try {
            route.openConnected(remote).apply { configureBlocking(false) }
        } catch (failure: Exception) {
            removeMapping(mapping)
            recordDrop(Socks5DatagramDropReason.UPSTREAM_FAILURE)
            return false
        }
        try {
            val actualRemote = channel.remoteAddress as? InetSocketAddress
                ?: throw IllegalStateException("Connected UDP endpoint missing")
            mapping.channel = channel
            mapping.remoteAddress = actualRemote
            channel.register(selector, SelectionKey.OP_READ, mapping)
            return true
        } catch (failure: Exception) {
            runCatching { channel.close() }
            removeMapping(mapping)
            recordDrop(Socks5DatagramDropReason.UPSTREAM_FAILURE)
            return false
        }
    }

    private fun queuePending(mapping: Mapping, payload: ByteArray) {
        val charge = payload.size + Socks5WireCodec.encodeUdpDatagram(
            Socks5UdpDatagram(mapping.destination, payload),
        ).size - payload.size
        if (charge > maxPendingBytes - pendingBytes) {
            recordDrop(Socks5DatagramDropReason.PENDING_LIMIT)
            return
        }
        pendingBytes += charge
        mapping.pending.addLast(PendingDatagram(payload.copyOf(), charge))
    }

    private fun forwardToInternet(mapping: Mapping, payload: ByteArray) {
        val association = mapping.association
        if (!associationIsActive(association)) return
        val reservation = if (payload.isEmpty()) null else byteBudget.reserve(
            association.peerAddress,
            mapping.destination,
            Socks5TrafficDirection.TO_INTERNET,
            payload.size,
        ) ?: run {
            runCatching { onByteLimit() }
            association.close()
            return
        }
        try {
            val sent = mapping.channel?.write(ByteBuffer.wrap(payload)) ?: 0
            if (sent != payload.size) {
                recordDrop(Socks5DatagramDropReason.UPSTREAM_FAILURE)
                return
            }
            reservation?.commit()
        } catch (failure: Exception) {
            recordDrop(Socks5DatagramDropReason.UPSTREAM_FAILURE)
        } finally {
            reservation?.close()
        }
    }

    private fun readUpstreamPacket(mapping: Mapping, now: Long) {
        if (mappingSlots[mapping.key] !== mapping || !associationIsActive(mapping.association)) return
        repeat(MAX_READS_PER_KEY) {
            receiveBuffer.clear()
            val source = runCatching { mapping.channel?.receive(receiveBuffer) }.getOrNull() ?: return
            val sender = source as? InetSocketAddress ?: run {
                recordDrop(Socks5DatagramDropReason.UPSTREAM_FAILURE)
                return@repeat
            }
            val expected = mapping.remoteAddress
            if (expected == null || !sameEndpoint(sender, expected)) {
                recordDrop(Socks5DatagramDropReason.UPSTREAM_FAILURE)
                return@repeat
            }
            val payload = ByteArray(receiveBuffer.position())
            receiveBuffer.flip()
            receiveBuffer.get(payload)
            mapping.lastActivityNanos = now
            forwardToClient(mapping, sender, payload, now)
        }
    }

    private fun forwardToClient(
        mapping: Mapping,
        source: InetSocketAddress,
        payload: ByteArray,
        now: Long,
    ) {
        val association = mapping.association
        val clientPort = association.learnedClientPort ?: return
        if (!association.fromInternetRate.take(now)) {
            recordDrop(Socks5DatagramDropReason.RATE_LIMIT)
            return
        }
        val reply = try {
            Socks5WireCodec.encodeUdpDatagram(
                Socks5UdpDatagram(Socks5Endpoint(Socks5Address.Ip(source.address), source.port), payload),
            )
        } catch (failure: IllegalArgumentException) {
            recordDrop(Socks5DatagramDropReason.RESPONSE_TOO_LARGE)
            return
        }
        val reservation = if (payload.isEmpty()) null else byteBudget.reserve(
            association.peerAddress,
            Socks5Endpoint(Socks5Address.Ip(source.address), source.port),
            Socks5TrafficDirection.FROM_INTERNET,
            payload.size,
        ) ?: run {
            runCatching { onByteLimit() }
            association.close()
            return
        }
        try {
            val sent = association.channel.send(ByteBuffer.wrap(reply), InetSocketAddress(association.peerAddress, clientPort))
            if (sent != reply.size) {
                recordDrop(Socks5DatagramDropReason.CLIENT_SEND_FAILURE)
                return
            }
            reservation?.commit()
        } catch (failure: Exception) {
            recordDrop(Socks5DatagramDropReason.CLIENT_SEND_FAILURE)
        } finally {
            reservation?.close()
        }
    }

    private fun acceptsClient(association: Socks5DatagramAssociation, source: InetSocketAddress): Boolean {
        if (!sameAddress(source.address, association.peerAddress)) return false
        val expectedPort = association.learnedClientPort
        if (expectedPort != null) return source.port == expectedPort
        association.learnedClientPort = source.port
        return true
    }

    private fun associationIsActive(association: Socks5DatagramAssociation): Boolean {
        if (association.isClosing || closed.get()) return false
        return runCatching { association.isActive() }.getOrDefault(false).also {
            if (!it) association.close()
        }
    }

    private fun expireState(now: Long) {
        associations.values.toList().forEach { association ->
            if (!associationIsActive(association)) closeAssociationNow(association)
        }
        mappingSlots.values.toList().forEach { mapping ->
            if (mapping.resolving && now >= mapping.resolutionDeadlineNanos) {
                removeMapping(mapping)
                recordDrop(Socks5DatagramDropReason.DNS_FAILED)
            } else if (now - mapping.lastActivityNanos >= mappingIdleNanos) {
                removeMapping(mapping)
                emitEvent("udp_mapping_expired")
            }
        }
    }

    private fun closeAssociationNow(association: Socks5DatagramAssociation) {
        association.markClosing()
        associations.remove(association.id)
        mappingSlots.values.filter { it.association === association }.toList().forEach(::removeMapping)
        runCatching { association.channel.close() }
        if (association.releaseSlot()) associationSlots.release()
    }

    private fun removeMapping(mapping: Mapping) {
        if (mappingSlots.remove(mapping.key, mapping)) {
            runCatching { mapping.channel?.close() }
            mapping.pending.forEach { pendingBytes -= pending.chargeBytes }
            mapping.pending.clear()
        }
    }

    private fun isPublicDestination(address: InetAddress): Boolean =
        DestinationAddressPolicy.accepts(address, localAddresses)

    private fun targetKey(destination: Socks5Endpoint): TargetKey = TargetKey(
        host = when (val address = destination.address) {
            is Socks5Address.Ip -> address.value.hostAddress.lowercase()
            is Socks5Address.Domain -> address.value.lowercase()
        },
        port = destination.port,
    )

    private fun isValidDomain(host: String): Boolean {
        val normalized = host.removeSuffix(".")
        if (normalized.isEmpty() || normalized.length > MAX_DOMAIN_LENGTH) return false
        return normalized.split('.').all { label ->
            label.isNotEmpty() && label.length <= MAX_DOMAIN_LABEL_LENGTH &&
                label.first().isLetterOrDigit() && label.last().isLetterOrDigit() &&
                label.all { it.isLetterOrDigit() || it == '-' }
        }
    }

    private fun sameAddress(first: InetAddress, second: InetAddress): Boolean {
        val firstBytes = canonicalAddress(first)
        val secondBytes = canonicalAddress(second)
        return firstBytes.contentEquals(secondBytes)
    }

    private fun canonicalAddress(address: InetAddress): ByteArray {
        val bytes = address.address
        if (bytes.size == 16 && bytes.take(10).all { it == 0.toByte() } &&
            bytes[10] == 0xff.toByte() && bytes[11] == 0xff.toByte()
        ) return bytes.copyOfRange(12, 16)
        return bytes
    }

    private fun sameEndpoint(first: InetSocketAddress, second: InetSocketAddress): Boolean =
        first.port == second.port && sameAddress(first.address, second.address)

    private fun recordDrop(reason: Socks5DatagramDropReason) {
        runCatching { onDrop(reason) }
    }

    private fun emitEvent(category: String) {
        runCatching { onEvent(category) }
    }

    private fun post(command: () -> Unit): Boolean {
        if (closed.get()) return false
        commands.add(command)
        selector.wakeup()
        return true
    }

    private data class MappingKey(val associationId: Long, val target: TargetKey)
    private data class TargetKey(val host: String, val port: Int)
    private data class PendingDatagram(val payload: ByteArray, val chargeBytes: Int)

    private class Mapping(
        val key: MappingKey,
        val association: Socks5DatagramAssociation,
        val destination: Socks5Endpoint,
        now: Long,
    ) {
        val pending = ArrayDeque<PendingDatagram>()
        var channel: DatagramChannel? = null
        var remoteAddress: InetSocketAddress? = null
        var resolving = false
        var resolutionDeadlineNanos = Long.MAX_VALUE
        var lastActivityNanos = now
    }

    companion object {
        const val MAX_ASSOCIATIONS = 16
        const val MAX_REMOTE_MAPPINGS = 128
        const val MAX_PENDING_BYTES = 4 * 1024 * 1024
        private const val MAX_RECEIVE_BYTES = 65535
        private const val MAX_READS_PER_KEY = 16
        private const val MAX_DNS_ADDRESSES = 32
        private const val MAX_DOMAIN_LENGTH = 253
        private const val MAX_DOMAIN_LABEL_LENGTH = 63
        private const val DNS_WORKERS = 2
        private const val DNS_QUEUE_CAPACITY = 32
        private const val DNS_TIMEOUT_NANOS = 3_000_000_000L
        private const val MAPPING_IDLE_NANOS = 60_000_000_000L
        private const val SELECT_TIMEOUT_MILLIS = 250L
        private const val ASSOCIATION_REGISTER_TIMEOUT_MILLIS = 1_000L
        private const val ENGINE_CLOSE_TIMEOUT_MILLIS = 1_000L
    }
}

internal class Socks5PacketBucket(
    private val packetsPerSecond: Int,
    private val burst: Int,
) {
    private var tokens = burst.toDouble()
    private var lastNanos = System.nanoTime()

    fun take(nowNanos: Long): Boolean {
        val elapsed = (nowNanos - lastNanos).coerceAtLeast(0L)
        tokens = minOf(burst.toDouble(), tokens + elapsed.toDouble() * packetsPerSecond / 1_000_000_000.0)
        lastNanos = nowNanos
        if (tokens < 1.0) return false
        tokens -= 1.0
        return true
    }
}

private fun namedThreadFactory(name: String): ThreadFactory = ThreadFactory { task ->
    Thread(task, name).apply { isDaemon = true }
}
