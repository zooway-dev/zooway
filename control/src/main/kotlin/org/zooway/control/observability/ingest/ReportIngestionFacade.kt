package org.zooway.control.observability.ingest

import org.zooway.common.billing.mq.BillingMqMessage
import org.zooway.common.billing.mq.BillingMqRecord
import org.zooway.control.http.ControlProblem
import org.zooway.control.observability.MAX_REPORTED_EVENT_BYTES
import org.zooway.control.observability.archive.RequestArchiveService
import org.zooway.control.observability.archive.TraceService
import org.zooway.control.observability.external.ExternalObservability
import org.zooway.control.observability.inference.InferenceRecordService
import org.zooway.control.observability.invalidReport
import org.zooway.control.observability.readReportEvent
import org.zooway.control.observability.textValue
import java.io.IOException
import java.util.concurrent.Semaphore
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.transaction.TransactionException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

internal class ReportIngestionFacade(
    private val commits: ReportCommitService,
    mapper: ObjectMapper,
    private val traces: TraceService,
    private val acceptBilling: (List<JsonNode>) -> Boolean,
    private val inference: InferenceRecordService,
    private val archives: RequestArchiveService,
    external: ExternalObservability?,
) {
    private val reader = mapper.readerFor(ObjectNode::class.java)
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
    // Two concurrent ES writes can hold database connections. Billing must keep its own route to Control.
    private val elasticWrites = external?.elastic?.let { Semaphore(2) }
    private val log = LoggerFactory.getLogger(javaClass)

    fun receiveHttp(role: String, instance: String, stream: String, segment: String, offset: Long,
                bytes: ByteArray?, observed: Long?, fence: String? = null): ReportReceipt? {
        val permit = elasticWrites.takeIf { (stream == "trace" || stream == "inference") && bytes != null }
        if (permit != null && !permit.tryAcquire()) return null
        try {
            return receive(role, instance, stream, segment, offset, bytes, observed, fence)
        } catch (error: ControlProblem) {
            val code = error.body.properties?.get("code")
            if (code == "BILLING_WEEK_ARCHIVED" || code == "BILLING_WEEK_UNPREPARED") {
                log.warn("billing_report_waiting_for_month role={} instance={} segment={} offset={} code={} detail={}",
                    role, instance, segment, offset, code, error.reason)
            }
            throw error
        } catch (error: Exception) {
            if (error !is IOException && error !is DataAccessException && error !is TransactionException) throw error
            log.warn("Could not commit or inspect a log report ({})", error.javaClass.simpleName)
            return null
        } finally {
            permit?.release()
        }
    }

    fun receive(role: String, instance: String, stream: String, segment: String, offset: Long, body: ByteArray?,
                observed: Long? = null, fence: String? = null): ReportReceipt {
        val external = writesExternal(stream)
        return commits.receive(role, instance, stream, segment, offset, body, observed, fence, external) { pending ->
            val bytes = requireNotNull(body)
            var writes: ExternalWrite? = null
            val chunk = process(role, stream, pending, bytes) { events ->
                when {
                    external && bytes.isNotEmpty() -> { writes = prepareExternal(stream, events); 0 }
                    stream == "billing" -> { postBilling(events); 0 }
                    else -> storeObservations(stream, events)
                }
            }
            DecodedReport(chunk, writes)
        }
    }

    private fun process(role: String, stream: String, pending: ByteArray, body: ByteArray,
                        store: (List<ObjectNode>) -> Int): ReportChunk {
        if (stream == "inference" && !inference.captureEnabled) {
            val lines = body.count { it == 10.toByte() }
            return ReportChunk(lines, lines, if (body.last() == 10.toByte()) byteArrayOf() else discardedPartialLine)
        }
        // An older sender may split an event across a deployment change. Finish discarding that
        // one line before accepting freshly enabled events. A literal NUL cannot begin valid JSON.
        val (events, tail) = if (stream == "inference" && pending.contentEquals(discardedPartialLine)) {
            val newline = body.indexOf(10)
            if (newline < 0) return ReportChunk(0, 0, discardedPartialLine)
            parseLines(role, byteArrayOf(), body.copyOfRange(newline + 1, body.size))
        } else parseLines(role, pending, body)
        return ReportChunk(events.size,store(events),tail)
    }

    private fun writesExternal(stream: String) =
        stream == "trace" && traces.writesExternal || stream == "inference" && inference.writesExternal
    private fun prepareExternal(stream: String, events: List<ObjectNode>): ExternalWrite {
        if (stream == "trace") {
            val publish = traces.prepare(events)
            val summary = commits.prepareTrace(events)
            return ExternalWrite(publish) { summary() }
        }
        val (files, chat) = events.partition { it.textValue("event") == "archive_piece" }
        val storeFiles = archives.prepare(files)
        val storeFrames = inference.prepare(chat)
        return ExternalWrite({
            storeFiles()
            storeFrames()
        })
    }

    private fun storeObservations(stream: String, events: List<ObjectNode>): Int = when (stream) {
        "trace" -> traces.store(events).also { commits.storeTrace(events) }
        "inference" -> {
            val (files, chat) = events.partition { it.textValue("event") == "archive_piece" }
            archives.store(files)
            inference.store(chat)
        }
        "usage" -> {
            // Use the same ID order as other reporters before taking request row locks.
            for (event in events) {
                val valid = when (event.textValue("service")) {
                    "gateway" -> event.textValue("event") in setOf("gateway_request_finished","native_delivery","request_outcome")
                    "protocol" -> event.textValue("event") in setOf("attempt_finished","realtime_response_usage","media_upstream_result","inference_upstream_result")
                    else -> false
                }
                if (!valid) invalidReport("Unsupported token usage event or producer")
            }
            if (events.any { it.textValue("requestId") == null }) invalidReport("Missing usage request ID")
            val finishes = events.filter { it.textValue("event") == "gateway_request_finished" }
            val metered = events.filter { it.textValue("event") != "gateway_request_finished" || it.has("attemptCount") }
            commits.storeUsage(metered, finishes)
            0
        }
        else -> invalidReport("Unknown report stream")
    }

    fun consumeObservations(records: List<BillingMqRecord>) {
        try {
            persistObservations(records)
        } catch (failure: RuntimeException) {
            if (!invalidObservation(failure)) throw failure
            for (record in records) {
                try {
                    persistObservations(listOf(record))
                } catch (invalid: RuntimeException) {
                    if (!invalidObservation(invalid)) throw invalid
                    org.slf4j.LoggerFactory.getLogger(javaClass).warn(
                        "observation_mq_discarded topic={} partition={} offset={} reason={}",
                        record.position.topic, record.position.partition, record.position.offset, invalid.javaClass.simpleName)
                }
            }
        }
    }

    private fun invalidObservation(error: RuntimeException): Boolean = when (error) {
        is org.springframework.web.server.ResponseStatusException -> error.statusCode.is4xxClientError
        is java.time.DateTimeException, is IllegalArgumentException, is ArithmeticException -> true
        is org.springframework.dao.DataAccessException -> (error.mostSpecificCause as? java.sql.SQLException)?.sqlState?.startsWith("22") == true
        else -> false
    }

    private fun persistObservations(records: List<BillingMqRecord>) {
        val streams = mutableMapOf<String, MutableList<ObjectNode>>()
        for (record in records) {
            val stream = record.stream ?: invalidReport("Missing observation stream")
            if (stream == "inference" && !inference.captureEnabled) continue
            checkLineSize(record.value.size)
            // An embedded Gateway publishes both service names through its single producer.
            val event = reader.readReportEvent("gateway", record.value)
            val request = event.textValue("requestId")
            if (request == null && event.hasNonNull("requestId")) invalidReport("Invalid observation request ID")
            val key = BillingMqMessage.observationKey(stream, request, event.path("service").asString())
            if (record.key != key) invalidReport("Observation request key mismatch")
            streams.getOrPut(stream, ::mutableListOf).add(event)
        }
        val projections = streams.filterKeys(::writesExternal).mapValues { (stream, events) ->
            val writes = prepareExternal(stream, events)
            writes.publish()
            writes.project
        }
        commits.projectMessages {
            for ((stream, events) in streams) {
                val project = projections[stream]
                if (project == null) storeObservations(stream, events) else project()
            }
        }
    }

    private companion object { val discardedPartialLine = byteArrayOf(0) }

    private fun parseLines(role: String, pending: ByteArray, appended: ByteArray): Pair<List<ObjectNode>, ByteArray> {
        val bytes = if (pending.isEmpty()) appended else pending + appended
        val events = mutableListOf<ObjectNode>()
        var start = 0
        // The committed pending prefix contains no newline, even if an old sender split a large event many times.
        for (i in pending.size until bytes.size) {
            if (bytes[i] != 10.toByte()) continue
            val length = i - start
            checkLineSize(length)
            if (length > 0 && (length != 1 || bytes[start] != 13.toByte())) events.add(reader.readReportEvent(role, bytes, start, length))
            start = i + 1
        }
        checkLineSize(bytes.size - start)
        val tail = if (start == 0) bytes else bytes.copyOfRange(start, bytes.size)
        return events to tail
    }

    private fun checkLineSize(size: Int) {
        if (size > MAX_REPORTED_EVENT_BYTES) invalidReport("JSONL event exceeds 16 MiB")
    }

    private fun postBilling(events: List<ObjectNode>) {
        if (!acceptBilling(events)) invalidReport("Invalid or unsupported billing event")
    }
}
