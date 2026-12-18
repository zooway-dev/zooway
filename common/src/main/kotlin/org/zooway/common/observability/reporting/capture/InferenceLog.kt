package org.zooway.common.observability.reporting.capture

import org.zooway.common.billing.mq.writeObservation
import org.zooway.common.observability.AttemptRef
import org.zooway.common.observability.RuntimeEvent
import org.zooway.common.observability.evidence.InferenceBodyGzip
import java.time.Instant
import org.slf4j.LoggerFactory
import tools.jackson.databind.json.JsonMapper

/** Only model bodies enter this appender. A piece fits in one reporting batch even after Base64 encoding. */
object InferenceLog {
    const val SSE_BLOCK_BYTES = 32 * 1024
    const val SSE_BLOCK_FRAMES = 64
    private val log = LoggerFactory.getLogger("org.zooway.events.inference")
    private val writer = JsonMapper.shared().writer()
    const val PIECE_BYTES = InferenceBodyGzip.PIECE_BYTES
    private val gzip = (System.getenv("ZOOWAY_INFERENCE_GZIP") ?: "true").lowercase().toBooleanStrict()
    val enabled: Boolean get() = log.isInfoEnabled

    fun request(attempt: AttemptRef, bytes: ByteArray, indexText: Boolean) =
        write("gateway", attempt, "chat_requesting", 0, 0, bytes, 0, bytes.size, true, indexText = indexText)

    fun gatewayError(attempt: AttemptRef, bytes: ByteArray) =
        write("gateway", attempt, "gateway_error_response", 0, 0, bytes, 0, bytes.size, true)

    fun body(attempt: AttemptRef, kind: String, bytes: ByteArray, indexText: Boolean = true) =
        write("protocol", attempt, kind, 0, 0, bytes, 0, bytes.size, true, indexText = indexText)

    fun write(service: String, attempt: AttemptRef, kind: String, index: Long, firstPiece: Long,
                       bytes: ByteArray, start: Int, end: Int, complete: Boolean, output: String? = null,
                       at: Instant = Instant.now(), previous: SearchTail? = null, indexText: Boolean = true): Long {
        if (!enabled) return firstPiece
        val delta = output?.toByteArray(Charsets.UTF_8) ?: byteArrayOf()
        val length = end - start
        val tail = previous ?: if (indexText && length > PIECE_BYTES) SearchTail() else null
        if (firstPiece == 0L) tail?.clear()
        var part = 0
        var piece = firstPiece
        do {
            val stop = minOf(part + PIECE_BYTES, maxOf(length, delta.size))
            val event = RuntimeEvent(service, kind, at, attempt.requestId(), attempt.attemptId())
            // New producers already made the block decision. Both ES collection paths must use the same single-frame ID.
            if (kind == "sse_chunk") event["standalone"] = true
            event["eventIndex"] = index
            event["piece"] = piece
            val raw = bytes.copyOfRange(start + minOf(part, length), start + minOf(stop, length))
            val last = complete && stop >= maxOf(length, delta.size)
            if (piece > 0 && tail != null) event["searchPrefix"] = tail.bytes
            val stored = if (gzip) InferenceBodyGzip.encode(raw) else raw
            event["body"] = stored
            if (stored !== raw) event["bodyEncoding"] = "gzip"
            if (part < delta.size) event["output"] = delta.copyOfRange(part, minOf(stop, delta.size))
            event["complete"] = last
            append(event)
            if (tail != null) tail.advance(raw, last)
            piece++
            part = stop
        } while (part < length || part < delta.size)
        return piece
    }

    fun append(event: RuntimeEvent) = log.writeObservation("inference", event, writer)

    /** The producer sees pieces in order. Carry the suffix on each line so either collector can replay it independently. */
    class SearchTail {
        companion object { const val MAX_BYTES = 257 * 4 }
        var bytes = byteArrayOf()
            private set

        internal fun clear() {
            if (bytes.isNotEmpty()) bytes = byteArrayOf()
        }

        internal fun advance(raw: ByteArray, complete: Boolean) {
            if (complete) {
                clear()
                return
            }
            if (raw.isEmpty()) return
            val fromRaw = minOf(raw.size, MAX_BYTES)
            val keep = minOf(bytes.size, MAX_BYTES - fromRaw)
            val joined = ByteArray(keep + fromRaw)
            bytes.copyInto(joined, 0, bytes.size - keep)
            raw.copyInto(joined, keep, raw.size - fromRaw)
            // UTF-8 continuation bytes begin with 10. Include one extra scalar for a character split by the producer.
            var starts = 0
            var begin = joined.size
            do {
                begin--
                if (joined[begin].toInt() and 0xc0 != 0x80) starts++
            } while (begin > 0 && starts < 257)
            bytes = if (begin == 0) joined else joined.copyOfRange(begin, joined.size)
        }
    }
}
