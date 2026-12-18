package org.zooway.control.taskconcurrency

import org.zooway.control.http.badInput
import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class TaskPermitReviewService(private val manager: TaskPermitReviewManager) {
    fun release(requestId: UUID, review: TaskConcurrencyReview) {
        val reason = review.reason.trim()
        if (reason.length !in 1..1000 || '\u0000' in reason) badInput("Provide a verification reason of 1 to 1000 characters")
        manager.release(requestId, reason)
    }
}
