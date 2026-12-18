package org.zooway.control.observability.local

import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.TreeSet
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

internal class LocalObservationIndex(private val maxEvents: Int, private val maxBytes: Long) {
    private data class Key(val service: String, val event: String, val attempt: String?, val response: String? = null)
    private class Stored(val data: ObjectNode, val time: Instant, val bytes: Int)
    private class Request(val id: String, var latest: Instant) {
        val events = mutableMapOf<Key, Stored>()
        val attempts = mutableSetOf<String>()
        val conflicts = mutableSetOf<String>()
        fun billing(event: String, attempt: String) = events[Key("protocol", event, attempt)]?.data
    }

    private val requests = mutableMapOf<String, Request>()
    private val byActivity = TreeSet(compareBy<Request>({ it.latest }, { it.id }))
    private var count = 0
    private var bytes = 0L
    private var evicted = 0L
    private var skipped = 0L
    private var cachedSummary: Map<String, Any?>? = null

    // One tailer writes while MVC request threads read. The monitor covers only the bounded in-memory window.
    // File I/O, JSON decoding and HTTP serialization happen outside it. An unchanged summary is served from cache.
    @Synchronized fun skipLine() {
        skipped++
        cachedSummary = null
    }

    fun add(stream: String, data: ObjectNode?, size: Int) {
        if (data == null || data.get("schemaVersion")?.isIntegralNumber != true ||
            data.get("schemaVersion").bigIntegerValue() != BigInteger.TWO) return skipLine()
        val service = data.text("service") ?: return skipLine()
        val event = data.text("event") ?: return skipLine()
        val requestId = data.text("requestId")?.takeIf { it.isNotBlank() && it.length <= 128 } ?: return skipLine()
        val attempt = data.text("attemptId")
        val billing = stream == "billing"
        if (billing && service == "gateway" && event == "request_outcome") return
        val allowed = when {
            billing -> service == "protocol" && (event in billingEvents || event in nativeEvents) && !attempt.isNullOrBlank()
            service == "gateway" -> event in gatewayEvents
            service == "protocol" -> event in protocolEvents || event in nativeEvents
            else -> false
        }
        if (!allowed || (attempt != null && attempt.length > 128)) return skipLine()
        val time = try { Instant.parse(data.text("timestamp") ?: return skipLine()) }
            catch (_: DateTimeParseException) { return skipLine() }
        val turn = if (event == "realtime_response_usage") data.text("upstreamResponseId") else null
        store(requestId, Key(service, event, attempt, turn), Stored(data, time, size), billing && event in billingEvents)
    }

    @Synchronized private fun store(requestId: String, key: Key, record: Stored, billing: Boolean) {
        val time = record.time
        val request = requests.getOrPut(requestId) { Request(requestId, time) }
        val previous = request.events[key]
        if (previous != null) {
            // Rotation copies and replays are common. Two different billing observations need manual reconciliation.
            if (billing && evidenceFields.any { previous.data.get(it) != record.data.get(it) } &&
                request.conflicts.add(requireNotNull(key.attempt))) cachedSummary = null
            return
        }
        byActivity.remove(request)
        request.latest = maxOf(time, request.latest)
        request.events[key] = record
        if (billing) request.attempts.add(requireNotNull(key.attempt))
        byActivity.add(request)
        count++
        bytes += record.bytes
        while (count > maxEvents || bytes > maxBytes) {
            val oldest = byActivity.removeFirst()
            requests.remove(oldest.id)
            count -= oldest.events.size
            bytes -= oldest.events.values.sumOf { it.bytes.toLong() }
            evicted++
        }
        cachedSummary = null
    }

    @Synchronized fun request(id: String): Map<String, Any?>? {
        val request = requests[id] ?: return null
        val events = request.events.entries.sortedWith(compareBy({ it.value.time }, { it.key.service },
            { it.key.event }, { it.key.attempt }))
        val attempts = request.attempts.sorted().map { attempt ->
            val start = request.billing("attempt_started", attempt)
            val finish = request.billing("attempt_finished", attempt)
            val status = attemptStatus(request, attempt, finish)
            val evidence = finish ?: start
            mapOf("attemptId" to attempt, "started" to (start != null), "finished" to (finish != null),
                "status" to status, "reason" to finish?.get("reason"), "durationMs" to finish?.get("durationMs"),
                "providerId" to evidence?.get("providerId"), "endpointId" to evidence?.get("endpointId"),
                "reconciliation" to finish?.get("reconciliation")?.takeUnless { status == "conflicting_records" })
        }
        // A later line can reintroduce a request whose earlier lines already left the window.
        return mapOf("requestId" to id, "events" to events.map { it.value.data }, "attempts" to attempts,
            "windowTruncated" to (evicted > 0))
    }

    @Synchronized fun summary(): Map<String, Any?> {
        cachedSummary?.let { return it }
        var attempts = 0
        var finishedAttempts = 0
        var confirmed = 0
        var missing = 0
        var conflicts = 0
        var unknown = 0
        var incomplete = 0
        var inconsistent = 0
        var reportedWrites = 0
        var finishedRequests = 0
        var withoutBilling = 0
        val requestTime = Durations()
        val attemptTime = Durations()
        val tokens = mutableMapOf<String, BigInteger?>()
        for (key in tokenFields) tokens[key] = null
        for (request in requests.values) {
            val finished = request.events.entries.firstOrNull { it.key.event == "gateway_request_finished" }
            if (finished != null) {
                finishedRequests++
                requestTime.add(finished.value.data)
            }
            if (request.attempts.isEmpty() && request.events.keys.none { it.event in nativeEvents }) withoutBilling++
            for (id in request.attempts) {
                attempts++
                val finish = request.billing("attempt_finished", id)
                if (finish != null) {
                    finishedAttempts++
                    attemptTime.add(finish)
                } else missing++
                val status = attemptStatus(request, id, finish)
                if (status != "consistent") {
                    when (status) {
                        "conflicting_records" -> conflicts++
                        "unknown" -> unknown++
                        "incomplete" -> incomplete++
                        "inconsistent" -> inconsistent++
                    }
                    continue
                }
                confirmed++
                val counts = requireNotNull(finish).get("reconciliation")
                for (key in tokenFields) {
                    val value = counts.count(key) ?: continue
                    tokens[key] = (tokens[key] ?: BigInteger.ZERO) + value
                    if (key == "cacheWriteTokens") reportedWrites++
                }
            }
        }
        val window = mapOf("maxEvents" to maxEvents, "maxBytes" to maxBytes, "events" to count, "bytes" to bytes,
            "evictedRequests" to evicted, "truncated" to (evicted > 0), "skippedLines" to skipped)
        return mapOf("requests" to requests.size, "finishedRequests" to finishedRequests,
            "requestsWithoutBilling" to withoutBilling, "attempts" to attempts, "finishedAttempts" to finishedAttempts,
            "confirmedAttempts" to confirmed, "pendingAttempts" to attempts - confirmed, "missingTerminalAttempts" to missing,
            "conflictingAttempts" to conflicts, "unknownUsageAttempts" to unknown, "incompleteUsageAttempts" to incomplete,
            "inconsistentUsageAttempts" to inconsistent, "cacheWriteReportedAttempts" to reportedWrites,
            "tokens" to tokens, "requestDurationMs" to requestTime.result(),
            "attemptDurationMs" to attemptTime.result(), "window" to window).also { cachedSummary = it }
    }

    private fun attemptStatus(request: Request, id: String, finish: ObjectNode?): String {
        if (id in request.conflicts) return "conflicting_records"
        if (finish == null) return "missing_terminal"
        val counts = finish.get("reconciliation") ?: return "unknown"
        return when (val status = counts.text("status")) {
            "consistent" -> if (requiredCounts.all { counts.count(it) != null }) status else "incomplete"
            "incomplete", "inconsistent" -> status
            else -> "unknown"
        }
    }

    private class Durations {
        var sum: BigInteger = BigInteger.ZERO
        var count = 0
        fun add(data: ObjectNode) {
            data.count("durationMs")?.let {
                sum += it
                count++
            }
        }
        fun result(): Map<String, Any?> = mapOf("count" to count, "sum" to sum,
            "average" to if (count == 0) null else BigDecimal(sum).divide(count.toBigDecimal(), 2, RoundingMode.HALF_UP))
    }

    private companion object {
        val billingEvents = setOf("attempt_started", "attempt_finished")
        val nativeEvents = setOf("media_upstream_result", "realtime_response_usage", "inference_upstream_result")
        val gatewayEvents = setOf("gateway_request_started", "gateway_route_selected", "gateway_request_error", "gateway_request_finished")
        val protocolEvents = setOf("protocol_request_finished", "upstream_attempt_started", "upstream_attempt_finished",
            "sse_downstream_detached")
        val requiredCounts = listOf("inputTokens", "cacheHitTokens", "cacheMissTokens", "outputTokens", "totalTokens")
        val tokenFields = requiredCounts + "cacheWriteTokens"
        val evidenceFields = listOf("api", "streaming", "providerId", "endpointId", "providerEndpointId", "model", "publicModel",
            "outboundModel", "providerResponseId", "providerRequestId", "reportedModel", "httpStatus", "reason", "usageFinal", "reconciliation")
    }
}

private fun JsonNode.text(name: String): String? = get(name)?.takeIf { it.isString }?.stringValue()
private fun JsonNode.count(name: String): BigInteger? =
    get(name)?.takeIf { it.isIntegralNumber }?.bigIntegerValue()?.takeIf { it.signum() >= 0 }
