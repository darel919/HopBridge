package com.github.darel919.hopbridge.proxy.socks

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

sealed interface Socks5Address {
    data class Ip(val value: InetAddress) : Socks5Address {
        init {
            require(value is Inet4Address || value is Inet6Address)
        }
    }

    data class Domain(val value: String) : Socks5Address {
        init {
            require(value.isNotEmpty() && value.length <= Socks5WireCodec.MAX_DOMAIN_BYTES)
            require(value.all { it.code in 33..126 })
        }
    }
}

data class Socks5Endpoint(
    val address: Socks5Address,
    val port: Int,
) {
    init {
        require(port in 0..65535)
    }
}

data class Socks5Command(val code: Int) {
    init {
        require(code in 0..255)
    }

    companion object {
        val CONNECT = Socks5Command(1)
        val BIND = Socks5Command(2)
        val UDP_ASSOCIATE = Socks5Command(3)
    }
}

data class Socks5Greeting(val methods: List<Int>)

data class Socks5Request(
    val command: Socks5Command,
    val endpoint: Socks5Endpoint,
)

data class Socks5Reply(
    val code: Int,
    val boundEndpoint: Socks5Endpoint,
) {
    init {
        require(code in 0..255)
    }
}

data class Socks5UdpDatagram(
    val destination: Socks5Endpoint,
    val payload: ByteArray,
)

sealed interface Socks5DecodeResult<out T> {
    data class Decoded<T>(val value: T) : Socks5DecodeResult<T>
    data class Rejected(val error: Socks5DecodeError) : Socks5DecodeResult<Nothing>
}

enum class Socks5DecodeError {
    TRUNCATED_MESSAGE,
    INVALID_VERSION,
    INVALID_METHOD_COUNT,
    INVALID_RESERVED_FIELD,
    UNSUPPORTED_ADDRESS_TYPE,
    INVALID_DOMAIN,
    TRAILING_BYTES,
    MESSAGE_TOO_LARGE,
    FRAGMENT_UNSUPPORTED,
}
