package org.zooway.protocol.llm.sse

import org.zooway.protocol.transport.InvalidUpstreamResponse
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

internal data class SseEventResult(val reason: String? = null, val data: String? = null, val reportedError: Boolean = false,
                                   val output: String? = null, val frames: List<ByteArray>? = null, val hide: Boolean = false, val unreadable: Boolean = false)

/** A public event becomes writable only after its protocol metadata has been inspected. */
internal class SseEventReader(
    private val maxEventBytes: Int,
    private val publicResponse: Boolean,
    private val attached: () -> Boolean,
    private val archive: SseInferenceLog,
    private val consumeEvent: (String?, String, Boolean, Long) -> SseEventResult,
    private val convertedEnd: (() -> List<ByteArray>)? = null,
) {
    private val frame = ByteArrayOutputStream()
    private val utf8 = Charsets.UTF_8.newDecoder()
    private var firstFrame = true
    private var hasLine = false
    private var afterCr = false
    private var afterBlankCr = false
    private var hiddenFrame = false
    private var size = 0
    private var oversized = false
    private val writingPublic: Boolean get() = publicResponse && attached()
    private var reportedError = false
    private var eventIndex = 1L
    private var nextPiece = 0L
    private var previousNextPiece = 0L
    private var receivedNanos = 0L
    private val watchFaults = archive.wantsFault()
    @Volatile private var readVersion = 0L
    @Volatile private var interrupted = false
    val endReason: String get() = terminalReason ?: if (reportedError) "upstream_error" else "eof"

    @Volatile var terminalReason: String? = null
        private set

    fun accept(bytes: ByteArray, emit: (ByteArray) -> Unit) {
        if (watchFaults) readVersion++
        receivedNanos = System.nanoTime()
        if (!publicResponse) emit(bytes)
        var start = 0
        try {
            read(bytes, emit, { end, output ->
                previousNextPiece = capture(bytes, start, end, true, output)
                start = end
                eventIndex++
                nextPiece = 0
            }, {
                // The LF completing a split blank CRLF still belongs to the preceding SSE event.
                archive.write(eventIndex - 1, previousNextPiece,
                    bytes, 0, 1, true)
                start = 1
            })
        } finally {
            // Keep partial, oversized and interrupted frames without buffering them until disconnect.
            if (start < bytes.size) nextPiece = capture(bytes, start, bytes.size, false, null)
            if (watchFaults) {
                readVersion++
                if (interrupted) interrupted()
            }
        }
    }

    private fun capture(bytes: ByteArray, start: Int, end: Int, complete: Boolean, output: String?) =
        archive.write(eventIndex, nextPiece, bytes, start, end, complete, output)

    fun interrupted() {
        if (!watchFaults || !archive.wantsFault()) return
        // A timeout can race the Netty reader. If it is between frame IDs defer to its finally block.
        interrupted = true
        val version = readVersion
        if (version and 1L != 0L || frame.size() == 0) return
        val index = eventIndex
        val raw = frame.toByteArray()
        if (raw.isNotEmpty() && readVersion == version) archive.partial(index, raw)
    }

    private fun read(bytes: ByteArray, emit: (ByteArray) -> Unit,
                            frameEnd: (Int, String?) -> Unit, splitBlankLf: () -> Unit) {
        var offset = 0
        while (offset < bytes.size && terminalReason == null) {
            if (afterCr) {
                afterCr = false
                if (bytes[offset] == LF) {
                    if (afterBlankCr) {
                        splitBlankLf()
                        if (writingPublic && convertedEnd == null && !hiddenFrame) emit(byteArrayOf(LF))
                    } else if (!oversized) frame.write(LF.toInt())
                    offset++
                    continue
                }
            }
            val start = offset
            while (offset < bytes.size && bytes[offset] != CR && bytes[offset] != LF) offset++
            if (offset > start) {
                hasLine = true
                count(offset - start, bytes, start, offset)
                if (!oversized) frame.write(bytes, start, offset - start)
            }
            if (offset == bytes.size) return

            val eol = offset++
            if (bytes[eol] == CR) {
                if (offset < bytes.size && bytes[offset] == LF) offset++
                else if (offset == bytes.size) {
                    afterCr = true
                    afterBlankCr = !hasLine
                }
            }
            if (hasLine) count(1, bytes, eol, offset) // Meter each line break once for CR, LF and CRLF.
            if (!oversized) frame.write(bytes, eol, offset - eol)
            if (!hasLine) {
                val output = if (oversized) null else dispatch(emit)
                frameEnd(offset, output)
                frame.reset()
                firstFrame = false
                oversized = false
                size = 0
            }
            hasLine = false
        }
    }

    fun end(emit: (ByteArray) -> Unit) {
        if (!writingPublic) return
        if (frame.size() > 0) flushTrailingFields(emit)
        convertedEnd?.invoke()?.forEach(emit)
    }

    private fun flushTrailingFields(emit: (ByteArray) -> Unit) {
        val bytes = frame.toByteArray()
        fun incomplete(): Nothing {
            archive.issue(eventIndex, "incomplete_frame", bytes)
            throw InvalidUpstreamResponse()
        }
        val text = decode(bytes) ?: incomplete()
        // EOF does not dispatch an incomplete data event. Non-data fields can still pass unchanged.
        lines(text) { start, end, _ ->
            val field = text.substring(start, end)
            if (field == "data" || field.startsWith("data:")) incomplete()
        }
        if (convertedEnd == null) emit(bytes)
    }

    private fun count(amount: Int, bytes: ByteArray, start: Int, end: Int) {
        if (oversized) return
        if (amount <= maxEventBytes - size) {
            size += amount
        } else {
            archive.oversized(eventIndex, frame, bytes, start, end, maxEventBytes)
            if (writingPublic) throw InvalidUpstreamResponse()
            oversized = true
            frame.reset()
        }
    }

    private fun dispatch(emit: (ByteArray) -> Unit): String? {
        val bytes = frame.toByteArray()
        val text = decode(bytes)
        if (text == null) {
            archive.issue(eventIndex, "invalid_utf8", bytes)
            if (writingPublic) throw InvalidUpstreamResponse()
            return null
        }
        var name: String? = null
        var hasControlField = false
        val data = StringBuilder()
        var dataLines = 0
        lines(text) { start, end, _ ->
            val line = text.substring(start, end)
            when {
                line == "id" || line.startsWith("id:") || line == "retry" || line.startsWith("retry:") -> hasControlField = true
                line == "event" -> name = ""
                line.startsWith("event:") -> name = line.substring(6).removePrefix(" ")
                line == "data" || line.startsWith("data:") -> {
                    if (dataLines++ > 0) data.append('\n')
                    if (line.length > 5) data.append(line.substring(5).removePrefix(" "))
                }
            }
        }
        val publish = writingPublic
        val result = try {
            if (data.isNotBlank()) consumeEvent(name, data.toString(), publish, receivedNanos) else SseEventResult()
        } catch (failure: InvalidUpstreamResponse) {
            archive.issue(eventIndex, "invalid_event", bytes)
            throw failure
        }
        if (result.unreadable) archive.issue(eventIndex, "invalid_json", bytes)
        else if (result.reportedError || result.reason == "upstream_error") archive.issue(eventIndex, "upstream_error", bytes)
        val rewritten = result.data?.let { replaceData(text, it) }
        if (archive.inspectBeforeCapture && !result.unreadable)
            archive.inspected(eventIndex, rewritten ?: bytes, result.output, result.reportedError || result.reason == "upstream_error")
        // A usage event can also change the EventSource resume cursor or reconnection delay.
        hiddenFrame = result.hide && !hasControlField
        if (result.reportedError) reportedError = true
        terminalReason = if (result.reason == "done" && reportedError) "upstream_error" else result.reason
        if (publish && convertedEnd != null) {
            result.frames?.forEach(emit)
            if (dataLines == 0 && text.startsWith(':')) emit(KEEP_ALIVE)
        } else if (publish && !hiddenFrame) {
            emit(rewritten ?: bytes)
        }
        return result.output
    }

    private fun replaceData(text: String, json: String): ByteArray {
        val rewritten = StringBuilder(text.length)
        var inserted = false
        if (firstFrame && text.startsWith('\uFEFF')) rewritten.append('\uFEFF')
        lines(text) { start, end, next ->
            val isData = text.regionMatches(start, "data", 0, 4) &&
                (end == start + 4 || (end > start + 4 && text[start + 4] == ':'))
            if (!isData) rewritten.append(text, start, next)
            else if (!inserted) {
                rewritten.append("data: ").append(json).append(text, end, next)
                inserted = true
            }
        }
        return rewritten.toString().toByteArray(Charsets.UTF_8)
    }

    private inline fun lines(text: String, read: (Int, Int, Int) -> Unit) {
        var start = if (firstFrame && text.startsWith('\uFEFF')) 1 else 0
        while (start < text.length) {
            var end = start
            while (end < text.length && text[end] != '\r' && text[end] != '\n') end++
            var next = end
            if (next < text.length) {
                next++
                if (text[end] == '\r' && next < text.length && text[next] == '\n') next++
            }
            read(start, end, next)
            start = next
        }
    }

    private fun decode(bytes: ByteArray): String? = try {
        utf8.decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        null
    }

    private companion object {
        val KEEP_ALIVE = ": keep-alive\n\n".toByteArray(Charsets.US_ASCII)
        const val CR: Byte = 13
        const val LF: Byte = 10
    }
}
