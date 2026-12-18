package org.zooway.control.tasks

import org.zooway.common.tasks.BatchResource
import org.zooway.control.http.badInput
import org.zooway.control.http.missing
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException

@Service
internal class BatchResourceService(
    private val query: BatchResourceQuery,
    private val manager: BatchResourceManager,
    private val receipts: TaskReceiptRepo,
) {
    fun save(requestHeader: String?, attemptHeader: String?, team: UUID, kind: String, id: String, resource: BatchResource) =
        manager.save(requestHeader, attemptHeader, team, kind, id, resource)

    fun get(team: UUID, kind: String, id: String, withFileTokenBound: Boolean=false): BatchResource {
        val file = query.find(team, kind, id) ?: missing()
        if (!withFileTokenBound || kind!="file" || file.purpose()!="batch") return file
        return file.withFileTokenBound(query.tokens(file.endpointId(), file.upstreamId()))
    }

    fun list(team: UUID, kind: String, limit: Int, ascending: Boolean, after: String?, purpose: String?, apis: Set<String>?): List<BatchResource> {
        if (limit !in 1..101) badInput("Invalid page size")
        val cursor = after?.let {
            val resource = query.find(team, kind, it) ?: missing()
            if (purpose != null && purpose != resource.purpose()) missing()
            if (!apis.isNullOrEmpty() && resource.mediaSubmission()?.api() !in apis) missing()
            resource
        }
        return query.list(team, kind, limit, ascending, cursor, purpose, apis)
    }

    fun mediaPage(team: UUID, kind: String, apis: Set<String>, page: Int, size: Int) =
        query.mediaPage(team, kind, apis, page, size)

    fun remove(team: UUID, kind: String, id: String) = receipts.remove(team, kind, id)

    fun canDelete(team: UUID, kind: String, id: String) {
        val file = query.find(team, kind, id) ?: missing()
        if (file.purpose() != "batch_output") return
        val pending = query.pending(team, file.inputFileId())
        if (pending == true) throw ResponseStatusException(HttpStatus.CONFLICT, "Batch usage collection pending")
    }

    fun observed(team: UUID, kind: String, id: String, status: String) = manager.observed(team, kind, id, status)
}
