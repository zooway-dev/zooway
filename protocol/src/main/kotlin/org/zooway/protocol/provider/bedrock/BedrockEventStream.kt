package org.zooway.protocol.provider.bedrock

import org.zooway.protocol.transport.InvalidUpstreamResponse
import java.nio.ByteBuffer
import java.util.zip.CRC32

/** One reader per upstream subscription. A TCP chunk can end anywhere in an AWS EventStream frame. */
internal class BedrockEventStream {
    private val prelude = ByteArray(12)
    private var buffer = prelude
    private var position = 0

    fun accept(bytes: ByteArray, archive: (Int, Int, Boolean) -> Unit, invalid: (ByteArray, Int) -> Unit,
               receive: (String, ByteArray, Int, Int) -> Unit) {
        var captured = 0
        var from = 0
        try {
            while (from < bytes.size) {
                val n = minOf(bytes.size - from, buffer.size - position)
                bytes.copyInto(buffer, position, from, from + n)
                position += n
                from += n
                if (position != buffer.size) continue
                if (buffer === prelude) {
                    inspect(invalid, ::beginFrame)
                    continue
                }
                try { inspect(invalid) { decode(receive) } } finally {
                    archive(captured, from, true)
                    captured = from
                }
                buffer = prelude
                position = 0
            }
        } finally {
            // A timeout, malformed prelude or abrupt EOF can leave only part of an event available for audit.
            if (captured < bytes.size) archive(captured, bytes.size, false)
        }
    }

    private inline fun inspect(invalid: (ByteArray, Int) -> Unit, check: () -> Unit) {
        try { check() } catch (failure: InvalidUpstreamResponse) {
            invalid(buffer, position)
            throw failure
        }
    }

    fun end(invalid: (ByteArray, Int) -> Unit) {
        if (position != 0) {
            invalid(buffer, position)
            throw InvalidUpstreamResponse()
        }
    }

    private fun beginFrame() {
        val head = ByteBuffer.wrap(prelude)
        val length = head.int
        val headers = head.int
        if (crc(prelude, 8) != head.int || length !in 16..(8 * 1024 * 1024) || headers !in 0..(length - 16) ||
            headers > 128 * 1024) throw InvalidUpstreamResponse()
        buffer = prelude.copyOf(length)
    }

    private fun decode(receive: (String, ByteArray, Int, Int) -> Unit) {
        val end = buffer.size - 4
        val bytes = ByteBuffer.wrap(buffer)
        if (crc(buffer, end) != bytes.getInt(end)) throw InvalidUpstreamResponse()
        val bodyStart = 12 + bytes.getInt(4)
        bytes.position(12).limit(bodyStart)
        var message: String? = null
        var type: String? = null
        while (bytes.hasRemaining()) {
            val name = takeString(bytes, unsignedByte(bytes))
            val wireType = unsignedByte(bytes)
            if (name == ":event-type" || name == ":message-type") {
                if (wireType != 7) throw InvalidUpstreamResponse()
                val value = takeString(bytes, unsignedShort(bytes))
                if (name == ":event-type" && type == null) type = value
                else if (name == ":message-type" && message == null) message = value
                else throw InvalidUpstreamResponse()
            } else skipValue(bytes, wireType)
        }
        // Exception and error messages have no event type. The upstream has already committed its HTTP 200.
        receive(if (message == "event") type ?: throw InvalidUpstreamResponse() else "error", buffer, bodyStart, end)
    }

    private fun skipValue(bytes: ByteBuffer, type: Int) {
        val size = when (type) {
            0, 1 -> 0
            2 -> 1
            3 -> 2
            4 -> 4
            5, 8 -> 8
            6, 7 -> unsignedShort(bytes)
            9 -> 16
            else -> throw InvalidUpstreamResponse()
        }
        if (size > bytes.remaining()) throw InvalidUpstreamResponse()
        bytes.position(bytes.position() + size)
    }

    private fun unsignedByte(bytes: ByteBuffer): Int {
        if (bytes.remaining() < 1) throw InvalidUpstreamResponse()
        return bytes.get().toInt() and 255
    }

    private fun unsignedShort(bytes: ByteBuffer): Int {
        if (bytes.remaining() < 2) throw InvalidUpstreamResponse()
        return bytes.short.toInt() and 65535
    }

    private fun takeString(bytes: ByteBuffer, length: Int): String {
        if (length > bytes.remaining()) throw InvalidUpstreamResponse()
        val value = String(bytes.array(), bytes.position(), length, Charsets.UTF_8)
        bytes.position(bytes.position() + length)
        return value
    }

    private fun crc(bytes: ByteArray, length: Int) = CRC32().apply { update(bytes, 0, length) }.value.toInt()
}
