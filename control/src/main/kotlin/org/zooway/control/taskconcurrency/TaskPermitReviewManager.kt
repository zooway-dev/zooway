package org.zooway.control.taskconcurrency

import org.zooway.control.http.missing
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException

@Service
internal class TaskPermitReviewManager(
    private val permits: TaskPermitRepo,
    private val tx: TransactionTemplate,
) {
    fun release(requestId: UUID, reason: String) {
        tx.executeWithoutResult {
            // A late provider receipt can change this job to running or terminal while an operator reviews it.
            val task = permits.lockTaskPermitState(requestId) ?: missing()
            if (task.released && task.reason == reason) return@executeWithoutResult
            val unresolved = task.timedOut || task.status in setOf("acceptance_unknown", "unknown") ||
                (task.conflictingJobs && task.status in setOf("succeeded", "failed", "cancelled", "expired", "rejected"))
            if (!task.hasRights || task.released || !unresolved || task.replayable) {
                throw ResponseStatusException(HttpStatus.CONFLICT, "Only an unresolved task with active rights and no pending submission may be released")
            }
            permits.release(requestId, reason)
        }
    }
}
