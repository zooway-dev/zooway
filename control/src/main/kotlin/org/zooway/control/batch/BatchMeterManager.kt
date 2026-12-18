package org.zooway.control.batch

import org.zooway.control.http.badInput
import org.zooway.control.http.missing
import java.time.Instant
import java.util.UUID
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

internal data class BatchCounts(val completed: Long?, val failed: Long?, val total: Long?, val status: String)

internal data class BatchLine(val request: String, val evidence: List<JsonNode>, val delivered: Int, val tokens: Long?)

internal open class BatchMeterManager(
    private val repo: BatchMeterRepo,
    private val tx: TransactionTemplate,
    private val mapper: ObjectMapper,
    private val acceptBatch: (List<JsonNode>) -> Boolean,
    private val batchUsage: (ObjectNode) -> Unit,
) {
    open fun book(job: String, terms: BatchTerms, page: List<BatchLine>) = tx.executeWithoutResult {
        repo.lockBatchForImport(job)
        if (terms.mode=="full") check(acceptBatch(page.flatMap { it.evidence }))
        val rows = page.groupBy { it.request }.toSortedMap().map { (request, lines) ->
            val counts = lines.mapNotNull { it.tokens }.distinct()
            val tokens = when (counts.size) { 0 -> -1L; 1 -> counts.first(); else -> -2L }
            arrayOf<Any>(job,request,lines.firstOrNull { it.delivered != -1 }?.delivered ?: -1,tokens)
        }
        repo.record(rows)
    }

    @Transactional
    open fun finish(id: String, counts: BatchCounts) {
        if (counts.status !in setOf("completed","failed","cancelled","expired")) badInput("Invalid terminal batch state")
        val task = repo.lockBatchForSettlement(id) ?: missing()
        val parent = (task["submission_request_id"] as UUID).takeUnless { it==UUID(0L,0L) }
        repo.observe(id, counts.status)
        val observed = repo.batchMeterTotals(id)
        val ok = observed["ok"] as Long
        val failed = observed["failed"] as Long
        // Cancelled or expired jobs may legitimately leave some input rows unexecuted.
        val expected = repo.expectedBatchRows(id, parent)
        val accounted = observed["missing_usage"] == 0L && (expected == null || counts.total == expected) && observed["items"] == ok + failed && counts.completed == ok && counts.failed == failed && counts.total != null &&
            counts.total >= ok + failed && (counts.status != "completed" || counts.total == ok + failed)
        val changed = repo.finishBatchMetering(id, accounted)
        if (task["accounting_mode"]=="usage-only" && parent!=null) {
            val n = (observed["measured"] as java.math.BigDecimal)
            val total = if (!accounted) -1L else runCatching { n.longValueExact() }.getOrDefault(-1L)
            batchUsage(mapper.createObjectNode().put("event","batch_usage").put("requestId",parent.toString())
                .put("attemptId",task["submission_attempt_id"].toString()).put("timestamp",Instant.now().toString())
                .put("startedAt",Instant.ofEpochMilli(task["created_at_ms"] as Long).toString())
                .put("api","openai-batch").put("teamId",task["team_id"].toString()).put("keyId",task["concurrency_key_id"].toString())
                .put("totalTokens",total))
        }
        if (task["accounting_mode"]=="full" && changed == 1 && accounted && parent != null) repo.releaseUnprocessedBatch(parent,id,counts.status)
    }

    @Transactional
    open fun observed(id: String, status: String?) {
        repo.observe(id, status)
    }

    @Transactional
    open fun later(id: String, status: String?) {
        repo.observe(id, status)
        repo.deferBatchMetering(id)
    }
}
