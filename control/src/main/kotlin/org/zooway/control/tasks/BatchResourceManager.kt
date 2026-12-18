package org.zooway.control.tasks

import org.zooway.common.tasks.BatchResource
import org.zooway.control.events.uuidOrNull
import org.zooway.control.http.badInput
import java.util.UUID
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.ObjectMapper

@Component
internal class BatchResourceManager(private val receipts: TaskReceiptRepo, private val mapper: ObjectMapper) {
    @Transactional
    fun save(requestHeader: String?, attemptHeader: String?, team: UUID, kind: String, id: String, resource: BatchResource): BatchResource? {
        val validPurpose = when (kind) {
            "file", "batch" -> resource.purpose() in setOf("batch", "batch_output")
            "media" -> resource.purpose() == "media_task" && resource.inputFileId() == null && !resource.mediaSubmission()?.api().isNullOrBlank()
            else -> false
        }
        if (id != resource.id() || kind != resource.kind() || resource.upstreamId().isNullOrBlank() || !validPurpose) badInput("Invalid upstream resource binding")
        val submission = resource.mediaSubmission()
        if (submission != null && (kind != "media" || listOf(submission.requestId(), submission.attemptId()).any {
                    it.isNullOrBlank() || it.length > 128 || it.any(Char::isISOControl)
                } || submission.gatewayStartedAt() == null || submission.attemptStartedAt() == null)) badInput("Invalid original media submission")
        val origin = submission?.let(mapper::writeValueAsString)
        val requestId = if (kind == "file") null else uuidOrNull(requestHeader)
            ?: badInput("Missing submission request ID")
        if (requestId != null) {
            val attempt = uuidOrNull(attemptHeader) ?: badInput("Missing submission attempt ID")
            if (submission != null && (submission.requestId() != requestId.toString() || submission.attemptId() != attempt.toString()))
                badInput("Media receipt belongs to another submission attempt")
            val bound = receipts.bind(requestId.toString(), attempt.toString(), team, resource, origin)
            if (bound == 1 && kind == "media") receipts.replay(resource.endpointId(),resource.upstreamId())
        } else {
            receipts.insertFile(team, kind, id, resource)
        }
        // Jobs retain their result file IDs after deletion. Re-reading a job may confirm the same binding.
        val existing = receipts.find(team, kind, id, requestId, includeDeleted = kind == "file" && resource.purpose() == "batch_output")
        if (existing == null || existing.endpointId() != resource.endpointId() || existing.upstreamId() != resource.upstreamId()
            || existing.publicModel() != resource.publicModel() || existing.purpose() != resource.purpose()
            || existing.inputFileId() != resource.inputFileId() || (submission != null && existing.mediaSubmission() != submission)) {
            // A second task confirmed for the same request stays in the attempt audit when this transaction commits.
            return null
        }
        return existing
    }

    @Transactional
    fun observed(team: UUID, kind: String, id: String, status: String) {
        receipts.observe(id, status, team, kind)
    }
}
