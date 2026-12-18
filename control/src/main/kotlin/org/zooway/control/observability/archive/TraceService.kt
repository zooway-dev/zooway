package org.zooway.control.observability.archive

import org.zooway.control.config.DeploymentTime
import org.zooway.control.http.HistoryWindow
import org.zooway.control.observability.auditMetadata
import org.zooway.control.observability.auditResponse
import org.zooway.control.observability.elastic.ElasticLogs
import org.zooway.control.observability.elastic.auditByRequest
import org.zooway.control.observability.elastic.auditEvents
import org.zooway.control.observability.elastic.auditPages
import org.zooway.control.observability.elastic.finishedRoutes
import org.zooway.control.observability.httpRoute
import org.zooway.control.observability.inference.query.InferencePageQuery
import org.zooway.control.observability.invalidReport
import org.zooway.control.observability.sha256
import org.zooway.control.observability.storedDurationMs
import org.zooway.control.observability.storedHttpStatus
import org.zooway.control.observability.textValue
import java.sql.Timestamp
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

internal class TraceService(
    private val traces: TraceQuery,
    private val repository: TraceRepo,
    private val mapper: ObjectMapper,
    private val elastic: ElasticLogs? = null,
    private val history: ElasticLogs? = elastic,
) {
    val writesExternal get() = elastic != null
    private val reader = mapper.readerFor(ObjectNode::class.java).with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)

    /** The deployment calendar controls visibility. The immutable UTC event key keeps replays in one partition. */
    fun store(events: List<ObjectNode>, collected: Boolean = false): Int = prepare(events, collected)()

    fun prepare(events: List<ObjectNode>, collected: Boolean = false): () -> Int {
        if (events.isEmpty()) return { 0 }
        val today = if (elastic == null) traces.today() else LocalDate.now(DeploymentTime.zone)
        val oldest = today.minusDays(29).atStartOfDay(DeploymentTime.zone).toInstant()
        val end = today.plusDays(3).atStartOfDay(DeploymentTime.zone).toInstant()
        var expired = 0
        val batch = mutableListOf<Array<Any?>>()
        val externalEvents = mutableListOf<ObjectNode>()
        for (event in events) {
            val at = try { Instant.parse(event.textValue("timestamp") ?: invalidReport("Missing trace timestamp")) }
                catch (_: DateTimeException) { invalidReport("Invalid trace timestamp") }
            val day = try { at.atZone(ZoneOffset.UTC).toLocalDate() }
                catch (_: DateTimeException) { invalidReport("Invalid trace timestamp") }
            if (at < oldest) {
                expired++
                continue
            }
            if (at >= end) invalidReport("Trace timestamp exceeds the prepared partition window")
            val service = event.textValue("service")
            val kind = event.textValue("event")
            val request = event.textValue("requestId")
            val attempt = event.textValue("attemptId")
            val metadata = auditMetadata(event)
            if (elastic != null) {
                if (!collected) {
                    elastic.indices.validateAlternateTime(metadata)
                    externalEvents += metadata
                }
                continue
            }
            val payload = metadata.toString()
            // Unattributed diagnostics have no stable request key. Exact copies can still be recognized.
            val identity = when {
                request == null -> mapper.writeValueAsBytes(event)
                kind == "realtime_response_usage" -> mapper.writeValueAsBytes(listOf(service, kind, request, attempt, event.textValue("upstreamResponseId")))
                else -> mapper.writeValueAsBytes(listOf(service, kind, request, attempt))
            }
            batch.add(arrayOf(day, sha256(identity), Timestamp.from(at.truncatedTo(ChronoUnit.MICROS)), service, kind, request.orEmpty(), attempt.orEmpty(),
                event.textValue("teamId").orEmpty(), event.textValue("publicModel").orEmpty(), event.textValue("endpointId").orEmpty(),
                event.storedHttpStatus(), event.storedDurationMs(), payload))
        }
        return {
            repository.store(batch)
            if (!collected) elastic?.storeTrace(externalEvents)
            expired
        }
    }

    // Apply the field allowlist again when reading previously stored events.
    fun request(id: String): Map<String, Any> {
        val cutoff = DeploymentTime.startOfDay(Instant.now(), 29)
        val local = traces.request(id, cutoff)
        val events = merge(local,history?.auditEvents(listOf(id),null,null,null,cutoff,null,false,1001).orEmpty(),false,1001)
        if (events.isEmpty()) throw ResponseStatusException(HttpStatus.NOT_FOUND)
        return mapOf("requestId" to id, "events" to events.take(1000), "truncated" to (events.size > 1000))
    }

    /** Only the already authorized page of IDs, one indexed lookup per store. Never return the audit payload. */
    fun finishedRoutes(ids: List<String>, query: InferencePageQuery): Map<String, Map<String, String>> {
        if (ids.isEmpty()) return emptyMap()
        val cutoff = DeploymentTime.startOfDay(Instant.now(), 29)
        val routes = mutableMapOf<String, Map<String, String>>()
        for (payload in query.finishedTraces(ids, cutoff)) {
            val event = reader.readValue<ObjectNode>(payload)
            val id = event.textValue("requestId") ?: continue
            val route = event.httpRoute()
            if (route.isNotEmpty()) routes[id] = route
        }
        val missing = ids.filterNot(routes::containsKey)
        if (missing.isNotEmpty()) for (event in history?.finishedRoutes(missing, cutoff).orEmpty()) {
            val id = event.textValue("requestId") ?: continue
            routes[id] = event.httpRoute()
        }
        return routes
    }

    fun requestPageEvents(ids: List<String>): List<ObjectNode> {
        if (ids.isEmpty()) return emptyList()
        val cutoff = DeploymentTime.startOfDay(Instant.now(), 29)
        val local = traces.page(ids, cutoff)
        val target = history ?: return local
        val byRequest = local.groupBy { it.textValue("requestId") }
        return ids.zip(target.auditByRequest(ids,cutoff)).flatMap { (id,rows) -> merge(byRequest[id].orEmpty(),rows,false,1000) }
    }

    fun events(teamId: String?, model: String?, endpoint: String?, status: Int?, from: Instant?, to: Instant?,
               limit: Int): Map<String, Any> {
        val window = HistoryWindow.require(from,to,HistoryWindow.OBSERVATION_DAYS)
        if (limit !in 1..500) throw ResponseStatusException(HttpStatus.BAD_REQUEST)
        val cutoff = DeploymentTime.startOfDay(Instant.now(), 29)
        val first = maxOf(window.from,cutoff)
        if (first >= window.to) return mapOf("events" to emptyList<Any>(), "truncated" to false)
        val local = traces.events(teamId, model, endpoint, status, first, window, cutoff, limit)
        val remote = when {
            history == null -> emptyList()
            teamId == null -> history.auditEvents(null,model,endpoint,status,first,window.to,true,limit+1)
            else -> teamEvents(history,teamId,model,endpoint,status,first,window.to,limit+1,cutoff)
        }
        val events = merge(local,remote,true,limit+1)
        return mapOf("events" to events.take(limit), "truncated" to (events.size > limit))
    }

    private fun teamEvents(target: ElasticLogs, team: String, model: String?, endpoint: String?, status: Int?,
                           from: Instant, to: Instant?, limit: Int, cutoff: Instant): List<ObjectNode> {
        // Check ownership only for request IDs actually returned in the selected interval.
        val result = ArrayList<ObjectNode>(limit)
        for (page in target.auditPages(model,endpoint,status,from,to)) {
            val ids = page.mapNotNull { it.textValue("requestId") }.distinct().toTypedArray()
            val owned = traces.owned(team, cutoff, ids)
            result += page.filter { it.textValue("requestId") in owned }.take(limit-result.size)
            if (result.size==limit) break
        }
        return result
    }

    private fun merge(local: List<ObjectNode>, external: List<ObjectNode>, descending: Boolean, limit: Int): List<ObjectNode> {
        if (external.isEmpty()) return local.take(limit)
        val dates = compareBy<ObjectNode> { Instant.parse(it.textValue("timestamp")) }
        val order = (if (descending) dates.reversed() else dates).thenBy { it.textValue("requestId") }
            .thenBy { it.textValue("attemptId") }.thenBy { it.textValue("service") }.thenBy { it.textValue("event") }
            .thenBy { it.textValue("upstreamResponseId") }
        return (external.map(mapper::auditResponse) + local).distinctBy { e ->
            if (e.textValue("requestId") == null) e else listOf(e.textValue("requestId"),e.textValue("attemptId"),
                e.textValue("service"),e.textValue("event"),e.textValue("upstreamResponseId"))
        }.sortedWith(order).take(limit)
    }
}
