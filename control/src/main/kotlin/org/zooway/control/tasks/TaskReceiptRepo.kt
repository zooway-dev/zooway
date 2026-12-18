package org.zooway.control.tasks

import org.zooway.common.media.MediaSubmission
import org.zooway.common.tasks.BatchResource
import org.zooway.common.tasks.ProviderTaskTrace
import org.zooway.control.billing.ledger.awaitingVideoResult
import org.zooway.control.events.ReportedEvent
import org.zooway.control.events.string
import org.zooway.control.events.time
import org.zooway.control.events.uuidOrNull
import org.zooway.control.taskconcurrency.releaseTaskConcurrency
import org.zooway.control.tasks.store.batchReceiptResource
import org.zooway.control.tasks.store.bindTaskReceipt
import org.zooway.control.tasks.store.claimMediaPoll
import org.zooway.control.tasks.store.confirmTaskMeter
import org.zooway.control.tasks.store.deleteTaskResource
import org.zooway.control.tasks.store.insertTaskFile
import org.zooway.control.tasks.store.knownMediaResult
import org.zooway.control.tasks.store.lockMediaReceipt
import org.zooway.control.tasks.store.matchesMediaTask
import org.zooway.control.tasks.store.mediaMeterState
import org.zooway.control.tasks.store.observeTaskStatus
import org.zooway.control.tasks.store.saveTaskTrace
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Repository
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

internal fun bindSubmission(db: JdbcTemplate, requestId: String, attemptId: String?, team: UUID, resource: BatchResource, origin: String?): Int {
    if (resource.upstreamId().isNullOrBlank()) return 0
    val request = uuidOrNull(requestId) ?: return 0
    val attempt = uuidOrNull(attemptId) ?: return 0
    return db.bindTaskReceipt(request, attempt, team, resource, origin)
}

/** Provider observations may arrive out of order from several Pods. Recognized terminal outcomes are sticky. */
internal fun observeTask(db: JdbcTemplate, id: String, status: String?, team: UUID? = null, kind: String? = null) {
    val state = when (status) {
        "validating", "PENDING" -> "queued"
        "in_progress", "finalizing", "cancelling", "RUNNING" -> "running"
        "completed", "SUCCEEDED" -> "succeeded"
        "failed", "FAILED" -> "failed"
        "cancelled", "CANCELED" -> "cancelled"
        "expired" -> "expired"
        "UNKNOWN" -> "unknown"
        else -> return
    }
    val terminal = state in setOf("succeeded","failed","cancelled","expired")
    // A first terminal observation from a customer's GET can supply the missing evidence after timeout.
    // Queue one result-file fetch. Collector callbacks and duplicate GETs cannot schedule repeated polling.
    val changed = db.observeTaskStatus(id, team, kind, state, terminal && kind == "batch" && team != null)
    if (changed != null && terminal) releaseTaskConcurrency(db, changed)
}

/** Reuse the submission path and its transaction-bound connection for HTTP and MQ receipts. */
@Repository
internal class TaskReceiptRepo(private val db: JdbcTemplate, private val mapper: ObjectMapper) {
    fun bind(request: String, attempt: String, team: UUID, resource: BatchResource, origin: String?) =
        bindSubmission(db, request, attempt, team, resource, origin)

    fun insertFile(team: UUID, kind: String, id: String, resource: BatchResource) = db.insertTaskFile(team, kind, id, resource)

    fun find(team: UUID, kind: String, id: String, submission: UUID?, includeDeleted: Boolean) =
        db.loadResource(mapper, team, kind, id, submission, includeDeleted)

    fun remove(team: UUID, kind: String, id: String) = db.deleteTaskResource(team, kind, id)

    fun observe(id: String, status: String, team: UUID, kind: String) = observeTask(db, id, status, team, kind)

    fun matches(id: String, team: String?, taskId: String, endpoint: String, model: String?, api: String?) =
        db.matchesMediaTask(id, team, taskId, endpoint, model, api)

    fun <T : Any> claimPoll(endpoints: Set<String>, row: RowMapper<T>) = db.claimMediaPoll(endpoints, row)

    fun recordTaskTrace(request: UUID, attempt: UUID, owner: UUID,
                        endpoint: String, api: String, model: String, trace: ProviderTaskTrace) {
        db.saveTaskTrace(request, attempt, owner, endpoint, api, model, mapper.writeValueAsString(trace))
    }

    private fun recoverBatchReceipt(request: String, attempt: String, endpoint: String, model: String, native: String, file: String) {
        val requestId = uuidOrNull(request) ?: return
        val attemptId = uuidOrNull(attempt) ?: return
        val resource = db.batchReceiptResource(requestId, attemptId, endpoint, model, native, file) ?: return
        bindSubmission(db, request, attempt, resource.first, resource.second, null)
    }

    fun batch(report: ReportedEvent): Boolean {
        val data = report.data
        recoverBatchReceipt(report.requestId, report.attemptId, data.string("endpointId") ?: return false,
            data.string("publicModel") ?: return false, data.string("nativeTaskId")?.takeIf(String::isNotBlank) ?: return false,
            data.string("nativeInputFileId") ?: return false)
        return true
    }

    fun trace(report: ReportedEvent): Boolean {
        val data = report.data
        val team = uuidOrNull(data.string("teamId")) ?: return false
        val request = uuidOrNull(report.requestId) ?: return false
        val attempt = uuidOrNull(report.attemptId) ?: return false
        val endpoint = data.string("endpointId") ?: return false
        val api = data.string("api") ?: return false
        val model = data.string("publicModel") ?: return false
        val fields = data.path("providerTrace")
        val trace = ProviderTaskTrace(fields.string("providerId") ?: return false,
            fields.string("outboundModel") ?: return false, fields.string("providerRequestId") ?: return false,
            fields.time("startedAt") ?: return false)
        if (!trace.usable()) return false
        recordTaskTrace(request, attempt, team, endpoint, api, model, trace)
        return true
    }

    fun media(report: ReportedEvent, endpoint: String, native: String): String? {
        val event = report.data
        if (event.string("operation") == "query") {
            return applyMediaReceipt(event, endpoint, native)
        }
        if (event.string("operation") != "create" || event.string("reason") != "response" ||
            event.path("httpStatus").asInt() !in 200..299) return null
        val request = report.requestId
        val attempt = report.attemptId
        val team = uuidOrNull(event.string("teamId")) ?: return null
        val start = event.time("gatewayStartedAt") ?: return null
        val api = event.string("api") ?: return null
        val model = event.string("publicModel") ?: return null
        val evidence = MediaSubmission(api, request, attempt, start, event.time("startedAt") ?: return null,
            event.get("hasInputVideo")?.takeIf { it.isBoolean }?.booleanValue(),
            event.get("webSearchRequested")?.takeIf { it.isBoolean }?.booleanValue())
        val resource = BatchResource(BatchResource.publicId(team.toString(), "media", endpoint, native), "media", endpoint,
            model, native, "media_task", null, start.toEpochMilli(), evidence)
        if (bindSubmission(db, request, attempt, team, resource, mapper.writeValueAsString(evidence)) == 1)
            replay(endpoint, native)
        return applyMediaReceipt(event, endpoint, native)
    }

    fun replay(endpoint: String, native: String) {
        val known = db.knownMediaResult(endpoint, native) ?: return
        val id = applyMediaReceipt(mapper.readTree(known),endpoint,native) ?: return
        confirm(id, endpoint, native)
    }

    /** The query's requestId belongs to the GET. Resolve the owned creation by its original binding. */
    fun applyMediaReceipt(event: JsonNode, endpoint: String, native: String): String? {
        val status = event.string("taskStatus") ?: return null
        val creation = when (event.string("operation")) {
            "query" -> null
            "create" -> {
                if (status !in setOf("SUCCEEDED","FAILED","CANCELED")) return null
                val request = uuidOrNull(event.string("requestId")) ?: return null
                val attempt = uuidOrNull(event.string("attemptId")) ?: return null
                request to attempt
            }
            else -> return null
        }
        val row = db.lockMediaReceipt(endpoint, native, event.string("teamId"), event.string("publicModel"),
            event.string("api"), creation) ?: return null
        observeTask(db, row.first, status)
        if (status !in setOf("SUCCEEDED","FAILED","CANCELED","UNKNOWN") || (status == "UNKNOWN" && row.second)) return null
        return row.first
    }

    /** Use the ledger's merged quantities and tariff validation. A nonempty usage object may still omit billable seconds. */
    fun confirm(id: String, endpoint: String, native: String) {
        val state = db.mediaMeterState(id, endpoint, native) { r, _ ->
            val merged = mapper.readTree(r.getString("payload"))
            val missingSearch = r.getBoolean("search_requested") && merged.string("taskStatus") == "SUCCEEDED" &&
                !merged.at("/usage/tool_usage").hasNonNull("web_search")
            if (merged.awaitingVideoResult() || missingSearch) null else r.getString("state")
        } ?: return
        db.confirmTaskMeter(id, state)
    }
}
