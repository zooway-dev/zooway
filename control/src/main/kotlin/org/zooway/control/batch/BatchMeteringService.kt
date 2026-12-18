package org.zooway.control.batch

import org.zooway.common.billing.BatchMeterJob
import org.zooway.control.events.counter
import org.zooway.control.events.string
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import org.zooway.control.http.missing
import org.zooway.control.pricing.tokenUsageStatus
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

internal data class BatchRows(val providerId: String, val items: List<JsonNode>)

@Service
internal class BatchMeteringService(
    private val repo: BatchMeterRepo,
    private val query: BatchTaskQuery,
    private val manager: BatchMeterManager,
    private val mapper: ObjectMapper,
) {
    fun claim(endpoints: Set<String>): List<BatchMeterJob> {
        if (endpoints.isEmpty()) return emptyList()
        return repo.claim(endpoints) { row, _ ->
            BatchMeterJob(row.getString(1), row.getString(2), row.getString(3), row.getString(4), row.getString(5), row.getString(6))
        }
    }

    fun importItems(id: String, rows: BatchRows) {
        if (rows.providerId.isBlank() || rows.items.size !in 1..64) badInput("Invalid batch meter page")
        val terms = query.terms(id) ?: missing()
        val hashes = rows.items.map { item ->
            val customHash = item.string("customIdHash")
            if (customHash == null || customHash.length != 64 || customHash.any { it !in '0'..'9' && it !in 'a'..'f' })
                badInput("Invalid custom ID digest")
            customHash
        }
        val identities = query.lineIdentities(id, terms, hashes)
        val page = rows.items.mapIndexedNotNull { index,item ->
            identities[hashes[index]]?.let { line(id,terms,rows.providerId,it,item) }
        }
        if (page.isNotEmpty()) {
            try { manager.book(id,terms,page) } catch (failure: RuntimeException) {
                val invalid = failure is org.springframework.dao.DataIntegrityViolationException ||
                    failure is org.springframework.web.server.ResponseStatusException && failure.statusCode.is4xxClientError
                if (!invalid || page.size == 1) throw failure
                // Keep the previously accepted prefix when a single provider line is invalid.
                // Connection failures and lock timeouts retry the whole page at the caller.
                page.forEach { manager.book(id,terms,listOf(it)) }
            }
        }
        val unmatched = hashes.firstOrNull { it !in identities }
        if (unmatched != null) {
            repo.markReview(id)
            // Stop this collection before its finish call can release funds on contradictory evidence.
            conflict("Batch result does not match the original file or reservation (custom_id SHA-256 $unmatched)")
        }
    }

    private fun line(job: String, terms: BatchTerms, provider: String, requestId: String, item: JsonNode): BatchLine {
        val code = item.path("statusCode").takeIf { it.isIntegralNumber && it.canConvertToInt() }?.intValue()
        val delivered = code != null && code in 200..299
        val failed = item.path("failed").asBoolean(false) || (code != null && !delivered)
        val stamp = terms.submitted.toString()
        val base = mapper.createObjectNode().put("schemaVersion", 2).put("requestId", requestId).put("attemptId", requestId)
            .put("api", "openai-batch").put("batchId", job).put("customId", item.string("customId")).put("customIdHash", item.string("customIdHash"))
            .put("publicModel", terms.model).put("startedAt", stamp).put("timestamp", stamp)
        val finish = base.deepCopy().put("service", "protocol").put("event", "attempt_finished")
            .put("providerId", provider).put("endpointId", terms.endpoint).put("reason", "batch_result")
            .put("usageFinal", true).put("providerResponseId", item.string("providerResponseId"))
        finish.set("reconciliation", item.get("reconciliation"))
        // A delivered row can precede its token counts. Record the attempt metadata now, reserving its
        // final evidence for the actual usage. Two different complete reports still conflict in the ledger.
        if (!failed && tokenUsageStatus(item.get("reconciliation")) in setOf("unknown", "incomplete"))
            finish.put("event", "attempt_started").put("usageFinal", false)
        val outcome = base.deepCopy().put("service", "gateway").put("event", "request_outcome")
            .put("keyId",terms.key?.toString())
            .put("teamId", terms.team.toString()).put("httpStatus", code)
            .put("delivery", when { delivered -> "delivered"; failed -> "undelivered"; else -> "unknown" })
            .put("deliveredAttemptId", requestId.takeIf { delivered })
        val evidence = if (terms.mode!="full") emptyList() else if (delivered || failed) listOf(finish,outcome) else listOf(finish)
        val tokens = if (terms.mode=="usage-only" && tokenUsageStatus(item.get("reconciliation"))=="consistent")
            counter(item.get("reconciliation"),"totalTokens") else null
        return BatchLine(requestId,evidence,when { delivered -> 1; failed -> 0; else -> -1 },tokens)
    }

    fun finish(id: String, counts: BatchCounts) = manager.finish(id, counts)
    fun observed(id: String, status: String?) = manager.observed(id, status)
    fun later(id: String, status: String?) = manager.later(id, status)
}
