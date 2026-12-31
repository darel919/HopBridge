package com.github.darel919.net2share.proxy.masque

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

internal sealed interface MasqueCapsuleRead {
    data class Datagram(val payload: ByteArray) : MasqueCapsuleRead
    data object Ignored : MasqueCapsuleRead
    data object End : MasqueCapsuleRead
}

internal class MasqueCapsuleFormatException(message: String) : IOException(message)

internal object MasqueCapsuleCodec {
    const val DATAGRAM_CAPSULE_TYPE = 0L
    const val CLOSE_STREAM_CAPSULE_TYPE = 1L
    const val UDP_CONTEXT_ID = 0L
    const val MAX_UDP_PAYLOAD_BYTES = 65527

    fun readNext(input: InputStream): MasqueCapsuleRead {
        val type = readVariableInteger(input, allowEnd = true) ?: return MasqueCapsuleRead.End
        if (type.value == CLOSE_STREAM_CAPSULE_TYPE) return MasqueCapsuleRead.End
        val length = readVariableInteger(input, allowEnd = false)!!.value
        if (type.value != DATAGRAM_CAPSULE_TYPE) {
            discard(input, length)
            return MasqueCapsuleRead.Ignored
        }
        if (length == 0L) throw MasqueCapsuleFormatException("The DATAGRAM capsule has no context identifier.")
        val capsuleValue = LimitedCapsuleInput(input, length)
        val context = readVariableInteger(capsuleValue, allowEnd = false)
            ?: throw MasqueCapsuleFormatException("The DATAGRAM context identifier is truncated.")
        if (context.byteCount.toLong() > length) {
            throw MasqueCapsuleFormatException("The DATAGRAM context identifier exceeds its capsule.")
        }
        val payloadLength = length - context.byteCount
        if (context.value != UDP_CONTEXT_ID) {
            discard(capsuleValue, payloadLength)
            return MasqueCapsuleRead.Ignored
        }
        if (payloadLength > MAX_UDP_PAYLOAD_BYTES) {
            throw MasqueCapsuleFormatException("The UDP payload exceeds the RFC 9298 limit.")
        }
        return MasqueCapsuleRead.Datagram(readBytes(capsuleValue, payloadLength.toInt()))
    }

    fun encodeDatagram(payload: ByteArray): ByteArray {
        require(payload.size <= MAX_UDP_PAYLOAD_BYTES)
        val output = ByteArrayOutputStream(payload.size + 3)
        writeVariableInteger(output, DATAGRAM_CAPSULE_TYPE)
        writeVariableInteger(output, payload.size.toLong() + 1)
        writeVariableInteger(output, UDP_CONTEXT_ID)
        output.write(payload)
        return output.toByteArray()
    }

    fun encodeCapsule(type: Long, value: ByteArray): ByteArray {
        require(type in 0..MAX_VARIABLE_INTEGER)
        require(value.size.toLong() <= MAX_VARIABLE_INTEGER)
        val output = ByteArrayOutputStream(value.size + 16)
        writeVariableInteger(output, type)
        writeVariableInteger(output, value.size.toLong())
        output.write(value)
        return output.toByteArray()
    }

    fun encodeVariableInteger(value: Long): ByteArray {
        val output = ByteArrayOutputStream(8)
        writeVariableInteger(output, value)
        return output.toByteArray()
    }

    fun decodeVariableInteger(bytes: ByteArray): Long? {
        val input = bytes.inputStream()
        val decoded = runCatching { readVariableInteger(input, allowEnd = true) }.getOrNull() ?: return null
        return decoded.value.takeIf { input.available() == 0 }
    }

    private fun writeVariableInteger(output: OutputStream, value: Long) {
        require(value in 0..MAX_VARIABLE_INTEGER)
        when {
            value < 64 -> output.write(value.toInt())
            value < 16384 -> writeFixed(output, value, 2, 1)
            value < (1L shl 30) -> writeFixed(output, value, 4, 2)
            else -> writeFixed(output, value, 8, 3)
        }
    }

    private fun writeFixed(output: OutputStream, value: Long, length: Int, prefix: Int) {
        val encoded = value.toByteArray(length)
        encoded[0] = (encoded[0].toInt() or (prefix shl 6)).toByte()
        output.write(encoded)
    }

    private fun Long.toByteArray(length: Int): ByteArray = ByteArray(length) { index ->
        val shift = (length - index - 1) * 8
        (this ushr shift).toByte()
    }

    private fun readVariableInteger(input: InputStream, allowEnd: Boolean): VariableInteger? {
        val first = input.read()
        if (first < 0) {
            if (allowEnd) return null
            throw EOFException("The variable integer is truncated.")
        }
        val length = 1 shl (first ushr 6)
        var value = (first and 0x3f).toLong()
        repeat(length - 1) {
            val next = input.read()
            if (next < 0) throw EOFException("The variable integer is truncated.")
            value = (value shl 8) or next.toLong()
        }
        return VariableInteger(value, length)
    }

    private fun readBytes(input: InputStream, length: Int): ByteArray {
        val bytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(bytes, offset, length - offset)
            if (count < 0) throw EOFException("The capsule payload is truncated.")
            if (count == 0) {
                val next = input.read()
                if (next < 0) throw EOFException("The capsule payload is truncated.")
                bytes[offset++] = next.toByte()
            } else {
                offset += count
            }
        }
        return bytes
    }

    private fun discard(input: InputStream, length: Long) {
        val buffer = ByteArray(DISCARD_BUFFER_BYTES)
        var remaining = length
        while (remaining > 0) {
            val requested = minOf(buffer.size.toLong(), remaining).toInt()
            val count = input.read(buffer, 0, requested)
            if (count < 0) throw EOFException("The capsule payload is truncated.")
            if (count == 0) {
                if (input.read() < 0) throw EOFException("The capsule payload is truncated.")
                remaining -= 1
            } else {
                remaining -= count
            }
        }
    }

    private data class VariableInteger(val value: Long, val byteCount: Int)

    private class LimitedCapsuleInput(
        private val input: InputStream,
        private var remaining: Long,
    ) : InputStream() {
        override fun read(): Int {
            if (remaining == 0L) return -1
            val value = input.read()
            if (value >= 0) remaining -= 1
            return value
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (remaining == 0L) return -1
            val boundedLength = minOf(length.toLong(), remaining).toInt()
            val count = input.read(bytes, offset, boundedLength)
            if (count > 0) remaining -= count
            return count
        }
    }

    private const val DISCARD_BUFFER_BYTES = 8192
    private const val MAX_VARIABLE_INTEGER = (1L shl 62) - 1
}
