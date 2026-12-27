package org.zooway.protocol.llm.sse

import org.zooway.common.observability.AttemptRef
import org.zooway.common.observability.reporting.capture.InferenceLog
import org.zooway.common.observability.RuntimeEvent
import java.time.Instant
import java.util.concurrent.TimeUnit
import reactor.core.Disposable
import reactor.core.scheduler.Scheduler
import reactor.core.scheduler.Schedulers

/** One upstream stream owns these frames, including the tail received after its HTTP client detaches. */
internal class SseInferenceLog(private val attempt: AttemptRef, private val clock: Scheduler = Schedulers.parallel(),
                            private val rawFrames: Boolean = true, private val answer: SseAnswer? = null,
                            private val indexText: Boolean = true, private val captureFault: (() -> Boolean)? = null,
                            val inspectBeforeCapture: Boolean = false) {
    private class Block(val at: Instant) {
        val frames = mutableListOf<Map<String, Any>>()
        var bytes = 0
        var timer: Disposable? = null
    }
    private var pending: Block? = null
    private var first = true
    private var draining = false
    private val searchTail = if (rawFrames && indexText) InferenceLog.SearchTail() else null
    // A bad frame can end both the parser and the HTTP exchange. Only those exceptional paths compete.
    private val loggedFault = captureFault?.let { java.util.concurrent.atomic.AtomicLong(-1) }
    fun wantsFault(): Boolean = !inspectBeforeCapture && captureFault?.invoke() == true

    // Never persist uninspected partial data when provider errors can contain private information.
    fun inspected(index: Long, frame: ByteArray, output: String?, failed: Boolean) {
        if (failed && captureFault?.invoke() == true)
            InferenceLog.write("protocol", attempt, "sse_chunk", index, 0, frame, 0, frame.size, true, indexText = indexText)
        write(index, 0, frame, 0, frame.size, true, output, inspected = true)
    }

    fun issue(index: Long, reason: String, frame: ByteArray? = null, end: Int = frame?.size ?: 0) {
        answer?.issue(index, reason)
        if (frame != null && wantsFault() && loggedFault?.getAndSet(index) != index)
            InferenceLog.write("protocol", attempt, "sse_chunk", index, 0, frame, 0, end, true, indexText = indexText)
    }

    fun oversized(index: Long, prefix: java.io.ByteArrayOutputStream, chunk: ByteArray, start: Int, end: Int, max: Int) {
        answer?.issue(index, "event_too_large")
        if (!wantsFault() || loggedFault?.getAndSet(index) == index) return
        val room = (max - prefix.size()).coerceAtLeast(0)
        prefix.write(chunk, start, minOf(room, end - start))
        val bytes = prefix.toByteArray()
        InferenceLog.write("protocol", attempt, "sse_chunk", index, 0, bytes, 0, bytes.size, false, indexText = indexText)
    }

    fun partial(index: Long, frame: ByteArray) {
        if (!wantsFault() || loggedFault?.getAndSet(index) == index) return
        InferenceLog.write("protocol", attempt, "sse_chunk", index, 0, frame, 0, frame.size, false, indexText = indexText)
    }

    fun write(index: Long, piece: Long, bytes: ByteArray, start: Int, end: Int, complete: Boolean, output: String? = null,
              inspected: Boolean = false): Long {
        if (inspectBeforeCapture && !inspected) return piece
        if (!rawFrames) {
            answer?.piece(index, end - start, complete)
            return piece
        }
        if (!InferenceLog.enabled) return piece
        val at = Instant.now()
        val length = end - start
        val delta = if (length <= InferenceLog.SSE_BLOCK_BYTES && complete && piece == 0L) output?.toByteArray() else null
        val size = length.toLong() + (delta?.size ?: 0)
        // The upstream callbacks are serial, but the expiry and shutdown callbacks can take this same block.
        // Hold only this attempt's monitor through publication to the diagnostic appender: shutdown must
        // observe the tail enqueued before it seals the log. No HTTP or filesystem call takes this monitor.
        synchronized(this) {
            if (!first && !draining && complete && piece == 0L && size <= InferenceLog.SSE_BLOCK_BYTES) {
                buffer(index, at, bytes.copyOfRange(start, end), delta, size.toInt())
                return 1
            }
            first = false
            flush()
        }
        return InferenceLog.write("protocol", attempt, "sse_chunk", index, piece, bytes, start, end, complete, output, at, searchTail, indexText)
    }

    private fun buffer(index: Long, at: Instant, raw: ByteArray, output: ByteArray?, size: Int) {
        if ((pending?.bytes ?: 0) + size > InferenceLog.SSE_BLOCK_BYTES) flush()
        val block = pending ?: Block(at).also {
            pending = it
            it.timer = clock.schedule({ synchronized(this) { if (pending === it) flush() } }, 1500, TimeUnit.MILLISECONDS)
        }
        val frame = mutableMapOf<String, Any>("eventIndex" to index, "timestamp" to at.toString(), "body" to raw)
        if (output != null && output.isNotEmpty()) frame["output"] = output
        block.frames += frame
        block.bytes += size
        if (block.frames.size == InferenceLog.SSE_BLOCK_FRAMES || block.bytes == InferenceLog.SSE_BLOCK_BYTES) flush()
    }

    @Synchronized fun drain() {
        draining = true
        flush()
    }

    private fun flush() {
        val block = pending ?: return
        pending = null
        block.timer?.dispose()
        val row = RuntimeEvent("protocol", "sse_block", block.at, attempt.requestId(), attempt.attemptId())
        row["frames"] = block.frames
        InferenceLog.append(row)
    }
}
