package org.zooway.control.api.admin.routing

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.taskconcurrency.TaskConcurrencyReview
import org.zooway.control.taskconcurrency.TaskPermitReviewService
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
internal class TaskConcurrencyAdminController(
    private val credentials: AccountCredentialsService,
    private val reviews: TaskPermitReviewService,
) {
    @PostMapping("/admin/billing/tasks/{requestId}/release-concurrency")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun release(request: HttpServletRequest, @PathVariable requestId: UUID, @RequestBody review: TaskConcurrencyReview) {
        credentials.admin(request)
        reviews.release(requestId, review)
    }
}
