package com.github.darel919.hopbridge.proxy.socks

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.nio.charset.StandardCharsets

object Socks5WireCodec {
    const val VERSION = 5
    const val METHOD_NO_AUTHENTICATION = 0
    const val METHOD_NO_ACCEPTABLE = 255
    const val REPLY_SUCCEEDED = 0
    const val REPLY_GENERAL_FAILURE = 1
    const val REPLY_RULESET_DENIED = 2
    const val REPLY_NETWORK_UNREACHABLE = 3
    const val REPLY_HOST_UNREACHABLE = 4
    const val REPLY_CONNECTION_REFUSED = 5
    const val REPLY_TTL_EXPIRED = 6
    const val REPLY_COMMAND_NOT_SUPPORTED = 7
    const val REPLY_ADDRESS_TYPE_NOT_SUPPORTED = 8
    const val MAX_DOMAIN_BYTES = 255
    const val MAX_GREETING_BYTES = 2 + 255
    const val MAX_REQUEST_BYTES = 4 + 1 + MAX_DOMAIN_BYTES + 2
    const val MAX_UDP_WIRE_BYTES = 65527

    fun selectNoAuthenticationMethod(greeting: Socks5Greeting): Int =
        if (METHOD_NO_AUTHENTICATION in greeting.methods) METHOD_NO_AUTHENTICATION else METHOD_NO_ACCEPTABLE

    fun encodeGreeting(methods: List<Int>): ByteArray {
        require(methods.isNotEmpty() && methods.size <= 255)
        require(methods.all { it in 0..255 })
        return byteArrayOf(VERSION.toByte(), methods.size.toByte()) + ByteArray(methods.size) { methods[it].toByte() }
    }

    fun encodeMethodSelection(method: Int): ByteArray {
        require(method in 0..255)
        return byteArrayOf(VERSION.toByte(), method.toByte())
    }

    fun decodeGreeting(bytes: ByteArray): Socks5DecodeResult<Socks5Greeting> {
        if (bytes.size > MAX_GREETING_BYTES) return rejected(Socks5DecodeError.MESSAGE_TOO_LARGE)
        val reader = WireReader(ByteArrayInputStream(bytes))
        return exactFrame(readGreeting(reader), reader, bytes.size)
    }

    fun readGreeting(input: InputStream): Socks5DecodeResult<Socks5Greeting> = readGreeting(WireReader(input))

    fun encodeRequest(request: Socks5Request): ByteArray = ByteArrayOutputStream().apply {
        write(VERSION)
        write(request.command.code)
        write(0)
        write(encodeEndpoint(request.endpoint))
    }.toByteArray()

    fun decodeRequest(bytes: ByteArray): Socks5DecodeResult<Socks5Request> {
        if (bytes.size > MAX_REQUEST_BYTES) return rejected(Socks5DecodeError.MESSAGE_TOO_LARGE)
        val reader = WireReader(ByteArrayInputStream(bytes))
        return exactFrame(readRequest(reader), reader, bytes.size)
    }

    fun readRequest(input: InputStream): Socks5DecodeResult<Socks5Request> = readRequest(WireReader(input))

    fun encodeReply(reply: Socks5Reply): ByteArray = ByteArrayOutputStream().apply {
        write(VERSION)
        write(reply.code)
        write(0)
        write(encodeEndpoint(reply.boundEndpoint))
    }.toByteArray()

    fun encodeUnsupportedCommandReply(): ByteArray = encodeReply(
        Socks5Reply(
            REPLY_COMMAND_NOT_SUPPORTED,
            Socks5Endpoint(Socks5Address.Ip(InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0))), 0),
        ),
    )

    fun decodeUdpDatagram(bytes: ByteArray): Socks5DecodeResult<Socks5UdpDatagram> {
        if (bytes.size > MAX_UDP_WIRE_BYTES) return rejected(Socks5DecodeError.MESSAGE_TOO_LARGE)
        val reader = WireReader(ByteArrayInputStream(bytes))
        val firstReserved = reader.readUnsignedByte() ?: return rejected(Socks5DecodeError.TRUNCATED_MESSAGE)
        val secondReserved = reader.readUnsignedByte() ?: return rejected(Socks5DecodeError.TRUNCATED_MESSAGE)
        if (firstReserved != 0 || secondReserved != 0) return rejected(Socks5DecodeError.INVALID_RESERVED_FIELD)
        val fragment = reader.readUnsignedByte() ?: return rejected(Socks5DecodeError.TRUNCATED_MESSAGE)
        if (fragment != 0) return rejected(Socks5DecodeError.FRAGMENT_UNSUPPORTED)
        val addressType = reader.readUnsignedByte() ?: return rejected(Socks5DecodeError.TRUNCATED_MESSAGE)
        val endpoint = readEndpoint(reader, addressType)
        if (endpoint is Socks5DecodeResult.Rejected) return endpoint
        val decodedEndpoint = (endpoint as Socks5DecodeResult.Decoded).value
        return Socks5DecodeResult.Decoded(
            Socks5UdpDatagram(decodedEndpoint, bytes.copyOfRange(reader.bytesRead, bytes.size)),
        )
    }

    fun encodeUdpDatagram(datagram: Socks5UdpDatagram): ByteArray {
        val endpointBytes = encodeEndpoint(datagram.destination)
        require(datagram.payload.size <= MAX_UDP_WIRE_BYTES - 3 - endpointBytes.size)
        return byteArrayOf(0, 0, 0) + endpointBytes + datagram.payload
    }

    private fun readGreeting(reader: WireReader): Socks5DecodeResult<Socks5Greeting> {
        val version = reader.readUnsignedByte() ?: return rejected(Socks5DecodeError.TRUNCATED_MESSAGE)
        if (version != VERSION) return rejected(Socks5DecodeError.INVALID_VERSION)
        val count = reader.readUnsignedByte() ?: return rejected(Socks5DecodeError.TRUNCATED_MESSAGE)
        if (count == 0) return rejected(Socks5DecodeError.INVALID_METHOD_COUNT)
        val methods = reader.readBytes(count) ?: return rejected(Socks5DecodeError.TRUNCATED_MESSAGE)
        return Socks5DecodeResult.Decoded(Socks5Greeting(methods.map { it.toInt() and 0xff }))
    }

    private fun readRequest(reader: WireReader): Socks5DecodeResult<Socks5Request> {
        val version = reader.readUnsignedByte() ?: return rejected(Socks5DecodeError.TRUNCATED_MESSAGE)
        if (version != VERSION) return rejected(Socks5DecodeError.INVALID_VERSION)
        val command = reader.readUnsignedByte() ?: return rejected(Socks5DecodeError.TRUNCATED_MESSAGE)
        val reserved = reader.readUnsignedByte() ?: return rejected(Socks5DecodeError.TRUNCATED_MESSAGE)
        if (reserved != 0) return rejected(Socks5DecodeError.INVALID_RESERVED_FIELD)
        val addressType = reader.readUnsignedByte() ?: return rejected(Socks5DecodeError.TRUNCATED_MESSAGE)
        val endpoint = readEndpoint(reader, addressType)
        if (endpoint is Socks5DecodeResult.Rejected) return endpoint
        return Socks5DecodeResult.Decoded(
            Socks5Request(Socks5Command(command), (endpoint as Socks5DecodeResult.Decoded).value),
        )
    }

    private fun readEndpoint(
        reader: WireReader,
        addressType: Int,
    ): Socks5DecodeResult<Socks5Endpoint> {
        val address = readAddress(reader, addressType)
        if (address is Socks5DecodeResult.Rejected) return address
        val high = reader.readUnsignedByte() ?: return rejected(Socks5DecodeError.TRUNCATED_MESSAGE)
        val low = reader.readUnsignedByte() ?: return rejected(Socks5DecodeError.TRUNCATED_MESSAGE)
        return Socks5DecodeResult.Decoded(
            Socks5Endpoint((address as Socks5DecodeResult.Decoded).value, (high shl 8) or low),
        )
    }

    private fun readAddress(
        reader: WireReader,
        addressType: Int,
    ): Socks5DecodeResult<Socks5Address> {
        val size = when (addressType) {
            1 -> 4
            4 -> 16
            3 -> {
                val domainSize = reader.readUnsignedByte() ?: return rejected(Socks5DecodeError.TRUNCATED_MESSAGE)
                if (domainSize == 0) return rejected(Socks5DecodeError.INVALID_DOMAIN)
                domainSize
            }
            else -> return rejected(Socks5DecodeError.UNSUPPORTED_ADDRESS_TYPE)
        }
        val bytes = reader.readBytes(size) ?: return rejected(Socks5DecodeError.TRUNCATED_MESSAGE)
        if (addressType == 3) {
            if (bytes.any { (it.toInt() and 0xff) !in 33..126 }) {
                return rejected(Socks5DecodeError.INVALID_DOMAIN)
            }
            return Socks5DecodeResult.Decoded(
                Socks5Address.Domain(String(bytes, StandardCharsets.US_ASCII)),
            )
        }
        val address = InetAddress.getByAddress(bytes)
        return Socks5DecodeResult.Decoded(Socks5Address.Ip(address))
    }

    private fun encodeEndpoint(endpoint: Socks5Endpoint): ByteArray {
        val addressBytes = ByteArrayOutputStream()
        when (val address = endpoint.address) {
            is Socks5Address.Ip -> {
                val bytes = address.value.address
                addressBytes.write(if (bytes.size == 4) 1 else 4)
                addressBytes.write(bytes)
            }
            is Socks5Address.Domain -> {
                val bytes = address.value.toByteArray(StandardCharsets.US_ASCII)
                addressBytes.write(3)
                addressBytes.write(bytes.size)
                addressBytes.write(bytes)
            }
        }
        addressBytes.write(endpoint.port ushr 8)
        addressBytes.write(endpoint.port)
        return addressBytes.toByteArray()
    }

    private fun <T> exactFrame(
        result: Socks5DecodeResult<T>,
        reader: WireReader,
        expectedSize: Int,
    ): Socks5DecodeResult<T> = when {
        result is Socks5DecodeResult.Rejected -> result
        reader.bytesRead != expectedSize -> rejected(Socks5DecodeError.TRAILING_BYTES)
        else -> result
    }

    private fun rejected(error: Socks5DecodeError): Socks5DecodeResult.Rejected =
        Socks5DecodeResult.Rejected(error)

    private class WireReader(private val input: InputStream) {
        var bytesRead = 0
            private set

        fun readUnsignedByte(): Int? {
            val value = input.read()
            if (value < 0) return null
            bytesRead += 1
            return value
        }

        fun readBytes(size: Int): ByteArray? {
            val bytes = ByteArray(size)
            var offset = 0
            while (offset < size) {
                val count = input.read(bytes, offset, size - offset)
                if (count < 0) return null
                if (count == 0) {
                    val value = readUnsignedByte() ?: return null
                    bytes[offset] = value.toByte()
                    offset += 1
                } else {
                    offset += count
                    bytesRead += count
                }
            }
            return bytes
        }
    }
}
