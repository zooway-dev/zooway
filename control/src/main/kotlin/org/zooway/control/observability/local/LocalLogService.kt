package org.zooway.control.observability.local

import org.zooway.control.config.LocalLogSettings
import org.zooway.control.observability.MAX_REPORTED_EVENT_BYTES
import org.zooway.control.observability.invalidReport
import org.zooway.control.observability.readReportEvent
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.slf4j.LoggerFactory
import org.springframework.web.server.ResponseStatusException
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

internal class LocalLogService(
    mapper: ObjectMapper,
    logSettings: LocalLogSettings,
    private val acceptBilling: (List<JsonNode>) -> Boolean,
) {
    private val interval = logSettings.pollInterval
    private val maxEvents = logSettings.maxEvents
    private val size = logSettings.maxBytes

    private val root = Path.of(logSettings.dir).toAbsolutePath().normalize()
    private val logs = LocalLogClient(root)
    private val delay = interval.toMillis().also { require(it > 0) { "Local log polling interval must be positive" } }
    private val maxBytes = size.toBytes().also { require(it > 0 && maxEvents > 0) { "Local log limits must be positive" } }
    private val worker = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("local-log-reader").factory())
    private val reader = mapper.readerFor(ObjectNode::class.java)
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
    private val log = LoggerFactory.getLogger(javaClass)
    private var cursors = mutableMapOf<LogFileId, Cursor>()

    @Volatile final var index = LocalObservationIndex(maxEvents, maxBytes)
        private set
    @Volatile final var status = ReaderStatus()
        private set

    @PostConstruct
    fun start() {
        worker.scheduleWithFixedDelay(::poll, 0, delay, TimeUnit.MILLISECONDS)
    }

    @PreDestroy
    fun stop() {
        worker.shutdownNow()
    }

    internal fun poll() {
        try {
            val sources = logs.files().sortedWith(compareBy({ it.modified }, { it.path.toString() }))
            val retained = sources.mapTo(mutableSetOf()) { it.id }
            val rebuild = cursors.keys.any { it !in retained } || sources.any { source ->
                val cursor = cursors[source.id]
                cursor != null && (source.size < cursor.offset ||
                    ((source.modified != cursor.modified || source.size != cursor.offset) && !source.matches(cursor.offset, cursor.anchor)))
            }
            // File retention and copy-truncation can remove observations. Publish a rebuilt view only when it is ready.
            val next = if (rebuild) LocalObservationIndex(maxEvents, maxBytes) else index
            val offsets = if (rebuild) mutableMapOf() else cursors
            var retrying = false
            for (source in sources) {
                if (Thread.currentThread().isInterrupted) return
                val cursor = offsets.getOrPut(source.id) {
                    val limit = if (source.id.stream == "billing") MAX_REPORTED_EVENT_BYTES else LOCAL_LINE_BYTES
                    Cursor(limit)
                }
                if (!scanSource(source, cursor, next)) retrying = true
            }
            index = next
            cursors = offsets
            status = ReaderStatus(Instant.now(), sources.size, status.failedScans + (if (retrying) 1 else 0), retrying)
        } catch (error: Exception) {
            if (worker.isShutdown) return
            if (!status.retrying) log.warn("Local log scan failed ({}), will retry", error.javaClass.simpleName)
            status = status.copy(failedScans = status.failedScans + 1, retrying = true)
        }
    }

    private fun scanSource(source: LogSource, cursor: Cursor, target: LocalObservationIndex): Boolean {
        try {
            if (source.size > cursor.offset) consume(source, cursor, target)
            cursor.modified = source.modified
            cursor.failedAt = null
            return true
        } catch (error: Exception) {
            if (worker.isShutdown) return false
            // Re-read the whole unacknowledged line, including a prefix buffered during an earlier poll.
            // An operator can repair it in place. Other Pods' files can still make progress.
            cursor.offset = cursor.lineStart
            cursor.resetLine()
            cursor.anchor = ByteArray(0)
            if (cursor.failedAt != cursor.offset) {
                val reason = (error as? ResponseStatusException)?.reason ?: error.javaClass.simpleName
                log.warn("Local log scan will retry file={} offset={} reason={}", root.relativize(source.path), cursor.offset, reason)
            }
            cursor.failedAt = cursor.offset
            return false
        }
    }

    private fun consume(source: LogSource, cursor: Cursor, target: LocalObservationIndex) {
        cursor.anchor = logs.read(source, cursor.offset) { buffer, n ->
            var start = 0
            val pending = mutableListOf<BillingLine>()
            for (end in 0 until n) {
                if (buffer[end] != 10.toByte()) continue
                cursor.append(buffer, start, end - start)
                cursor.offset += end - start
                try {
                    finishLine(source,cursor,target,pending)
                } catch (invalid: ResponseStatusException) {
                    flushBilling(pending,cursor,target)
                    throw invalid
                }
                if (pending.size==64) flushBilling(pending,cursor,target)
                cursor.offset++
                cursor.lineStart = cursor.offset
                cursor.resetLine()
                start = end + 1
            }
            flushBilling(pending,cursor,target)
            cursor.append(buffer, start, n - start)
            cursor.offset += n - start
        }
    }

    private data class BillingLine(val start: Long, val bytes: Int, val data: ObjectNode)

    private fun flushBilling(lines: MutableList<BillingLine>,cursor: Cursor,target: LocalObservationIndex) {
        if (lines.isEmpty()) return
        val next = cursor.lineStart
        cursor.lineStart = lines.first().start
        val accepted = try { acceptBilling(lines.map { it.data }) }
            catch (_: ResponseStatusException) { false }
        for (line in lines) {
            // Local files can be repaired in place. A refused batch is rolled back and retried by line
            // so its valid prefix remains visible and the next poll starts at the precise failing offset.
            if (!accepted) {
                cursor.lineStart = line.start
                if (!acceptBilling(listOf(line.data))) invalidReport("Invalid or unsupported billing event")
            }
            if (line.bytes<=LOCAL_LINE_BYTES) target.add("billing",line.data,line.bytes) else target.skipLine()
        }
        cursor.lineStart = next
        lines.clear()
    }

    private fun finishLine(source: LogSource, cursor: Cursor, target: LocalObservationIndex,pending: MutableList<BillingLine>) {
        val stream = source.id.stream
        if (cursor.oversize) {
            if (stream == "billing") invalidReport("JSONL event exceeds 16 MiB")
            target.skipLine()
            return
        }
        val bytes = cursor.line.toByteArray()
        if (bytes.isEmpty() || (bytes.size == 1 && bytes[0] == 13.toByte())) return
        if (stream == "billing") {
            val event = reader.readReportEvent(source.path.parent.parent.fileName.toString(),bytes)
            pending.add(BillingLine(cursor.lineStart,bytes.size,event))
            return
        }
        val data = try { reader.readValue<ObjectNode>(bytes) } catch (_: JacksonException) { null }
        if (bytes.size <= LOCAL_LINE_BYTES) target.add(stream, data, bytes.size) else target.skipLine()
    }

    data class ReaderStatus(
        val lastScan: Instant? = null,
        val files: Int = 0,
        val failedScans: Long = 0,
        val retrying: Boolean = false,
    )

    private class Cursor(private val maxLineBytes: Int) {
        var offset = 0L
        var lineStart = 0L
        var failedAt: Long? = null
        var modified: FileTime? = null
        var anchor = ByteArray(0)
        var line = ByteArrayOutputStream()
        var oversize = false

        fun resetLine() {
            line = ByteArrayOutputStream()
            oversize = false
        }

        fun append(bytes: ByteArray, start: Int, n: Int) {
            if (oversize || n == 0) return
            if (line.size() + n > maxLineBytes) {
                oversize = true
                line = ByteArrayOutputStream()
            } else line.write(bytes, start, n)
        }
    }

    private companion object { const val LOCAL_LINE_BYTES = 256 * 1024 }
}
