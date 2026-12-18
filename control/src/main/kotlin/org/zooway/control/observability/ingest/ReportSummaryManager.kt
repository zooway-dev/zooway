package org.zooway.control.observability.ingest

import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.billing.ledger.TokenWindowRepo
import org.zooway.control.config.DeploymentTime
import org.zooway.control.config.InferenceRetention
import org.zooway.control.customerrate.CustomerRateRepo
import org.zooway.control.customerrate.LateKeyCall
import org.zooway.control.events.id
import org.zooway.control.events.time
import org.zooway.control.observability.auditMetadata
import org.zooway.control.observability.invalidReport
import org.zooway.control.observability.storedDurationMs
import org.zooway.control.observability.storedHttpStatus
import org.zooway.control.observability.textValue
import java.sql.Timestamp
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

internal data class UsageSummarySeed(val request: String, val start: Instant, val first: JsonNode)

@Service
internal class ReportSummaryManager(
    private val repository: ModelRequestRepo,
    private val rates: CustomerRateRepo,
    private val tokens: TokenWindowRepo,
    private val tx: TransactionTemplate,
    mapper: ObjectMapper,
    history: InferenceRetention,
) {
    private val historyRetention = history.requestHistoryRetention
    private val usage = UsageHistory(mapper)

    fun store(events: List<ObjectNode>, externalTrace: Boolean,
              usageSeeds: List<UsageSummarySeed> = emptyList()): Map<String, Long> =
        prepare(events, externalTrace, usageSeeds)()

    fun prepare(events: List<ObjectNode>, externalTrace: Boolean,
                usageSeeds: List<UsageSummarySeed> = emptyList()): () -> Map<String, Long> {
        val now = Instant.now()
        val oldest = now.minus(historyRetention)
        val newestDay = now.atZone(ZoneOffset.UTC).toLocalDate().plusDays(2)
        val summaries = sortedMapOf<String, Summary>()
        val late = mutableListOf<LateKeyCall>()
        val undated = mutableSetOf<String>()
        for (event in events) {
            val kind = event.textValue("event")
            val service = event.textValue("service")
            val finish = service == "gateway" && kind == "gateway_request_finished"
            val route = service == "gateway" && kind == "gateway_route_selected"
            val measurement = service == "protocol" && kind == "upstream_attempt_finished"
            if (!finish && (!externalTrace || !route && !measurement)) continue
            val api = event.textValue("api")
            if (api == "unmatched" || finish && api == null) continue
            val request = event.textValue("requestId") ?: continue
            val attempt = event.textValue("attemptId") ?: continue
            // The trace reader validates timestamps before indexing these same events.
            val at = Instant.parse(event.textValue("timestamp"))
            val created = GatewayRequestId.createdAt(request)
            val start = created ?: at
            if (start < oldest) {
                val key = event.textValue("keyId").orEmpty()
                if (finish && key.isNotEmpty() && historyRetention < java.time.Duration.ofDays(30))
                    late.add(LateKeyCall(request,start.epochSecond/10,at,requireNotNull(api),event.storedHttpStatus(),key,
                        event.textValue("teamId").orEmpty(),event.textValue("userId").orEmpty()))
                continue
            }
            if (start.atZone(ZoneOffset.UTC).toLocalDate() > newestDay) invalidReport("Request ID exceeds the prepared partition window")
            if (created == null) undated.add(request)
            val summary = summaries.getOrPut(request) { Summary(request, start, at) }
            if (route && summary.routeTeam.isEmpty()) summary.routeTeam = event.textValue("teamId").orEmpty()
            when {
                finish && summary.finish == null -> {
                    summary.finish = event
                    if (event.hasNonNull("endpointId") && !summary.routes.has(attempt))
                        summary.routes.set(attempt, selected(event, "endpointId","businessId","publicModel"))
                }
                route && !summary.routes.has(attempt) -> summary.routes.set(attempt, selected(event, "endpointId","businessId","publicModel"))
                measurement && !summary.attempts.has(attempt) -> {
                    val metadata = auditMetadata(event)
                    val fields = selected(metadata, "endpointId","providerId","publicModel","streaming","ttftMs","usageFinal","reason")
                    metadata.get("reconciliation")?.let { fields.set("reconciliation",it) }
                    summary.attempts.set(attempt,fields)
                }
            }
        }
        // Lock the union of finishes and usage placeholders in request ID order. Separate upserts of
        // the two subsets can take A then B on one Control and B then A on another.
        for (seed in usageSeeds) {
            if (GatewayRequestId.createdAt(seed.request) == null) undated.add(seed.request)
            summaries.getOrPut(seed.request) { Summary(seed.request, seed.start, seed.start, seed.first) }
        }
        val batch = summaries.values.map { it.row() }
        return {
            if (late.isNotEmpty()) tx.executeWithoutResult { rates.retainLate(late,DeploymentTime.startOfDay(now,2).epochSecond/10) }
            repository.store(batch, undated)
            if (usageSeeds.isEmpty()) emptyMap() else batch.associate { it[0] as String to it[1] as Long }
        }
    }

    private class Summary(val request: String, val started: Instant, val at: Instant, val seed: JsonNode? = null) {
        var finish: ObjectNode? = null
        var routeTeam = ""
        val routes = JsonNodeFactory.instance.objectNode()
        val attempts = JsonNodeFactory.instance.objectNode()
        fun row(): Array<Any?> {
            val f = finish
            val occurred = (f?.textValue("timestamp")?.let(Instant::parse) ?: at).truncatedTo(ChronoUnit.MICROS)
            val identity = f ?: seed
            return arrayOf(request,started.epochSecond/10,identity?.textValue("attemptId").orEmpty(),
                Timestamp.from(occurred),identity?.textValue("api").orEmpty(),
                (if (identity == null) routeTeam else identity.textValue("teamId").orEmpty()),f?.textValue("userId").orEmpty(),identity?.textValue("keyId").orEmpty(),
                f?.textValue("publicModel").orEmpty(),f?.storedHttpStatus() ?: -1,f?.storedDurationMs() ?: -1L,
                f != null,routes.toString(),attempts.toString())
        }
    }

    private fun selected(event: ObjectNode, vararg names: String): ObjectNode {
        val fields = JsonNodeFactory.instance.objectNode()
        for (name in names) event.get(name)?.takeIf { it.isValueNode }?.let { fields.set(name,it) }
        return fields
    }

    /** Updated under the request row lock in the source/cursor transaction, regardless of producer ordering. */
    fun storeUsage(events: List<JsonNode>, finishes: List<ObjectNode> = emptyList(), taskAdmissionMs: Long? = null) {
        val groups = events.groupBy { it.id("requestId") ?: invalidReport("Missing usage request ID") }.toSortedMap()
        require(taskAdmissionMs == null || groups.size == 1)
        val now = Instant.now()
        val seeds = groups.mapNotNull { (id, batch) ->
            val first = batch.first()
            val time = first.time("timestamp") ?: invalidReport("Invalid usage time")
            val start = GatewayRequestId.createdAt(id) ?: taskAdmissionMs?.let(Instant::ofEpochMilli)
                ?: first.time("gatewayStartedAt") ?: first.time("startedAt") ?: time
            if (start < now.minus(historyRetention)) return@mapNotNull null
            if (start.atZone(ZoneOffset.UTC).toLocalDate() > now.atZone(ZoneOffset.UTC).toLocalDate().plusDays(2))
                invalidReport("Usage exceeds the prepared request window")
            UsageSummarySeed(id, start, first)
        }
        val buckets = store(finishes, externalTrace = false, usageSeeds = seeds)
        if (seeds.isEmpty()) return
        val ids = seeds.map { it.request }.toTypedArray()
        val days = ids.map { buckets.getValue(it) }.toTypedArray()
        val locked = repository.lockUsage(ids, days)
        val changed = linkedMapOf<String,StoredUsage>()
        val actual = linkedMapOf<String,Long>()
        for ((id, old) in locked) {
            val updated = usage.mergeRequest(groups.getValue(id), old, actual)
            if (updated != old) { changed[id] = updated; actual[id] = updated.total }
        }
        val windows = changed.keys.map(buckets::getValue)
        if (changed.isNotEmpty()) repository.updateUsage(changed, windows)
        // Only changed requests mark a rate window dirty. A late task meter corrects its admission window.
        val dirty = if (taskAdmissionMs == null || changed.isEmpty()) windows else listOf(taskAdmissionMs / 10_000)
        tokens.applyUsage(dirty, actual)
    }
}
