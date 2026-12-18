package org.zooway.control.api.internal.tasks

import org.zooway.common.billing.WalletReservation
import org.zooway.common.tasks.ProviderTaskTrace
import org.zooway.common.tasks.SubmissionResult
import org.zooway.common.tasks.TaskSubmission
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.taskconcurrency.TaskConcurrencyDenied
import org.zooway.control.tasks.TaskSpendingDenied
import org.zooway.control.tasks.TaskSubmissionService
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

@RestController
internal class TaskSubmissionsController(
    private val credentials: AccountCredentialsService,
    private val tasks: TaskSubmissionService,
) {
    @PutMapping("/internal/task-submissions/{id}", consumes = [MediaType.APPLICATION_OCTET_STREAM_VALUE])
    fun prepare(request: HttpServletRequest, @PathVariable id: UUID, @RequestParam attempt: UUID,
                @RequestParam owner: UUID, @RequestParam api: String, @RequestParam endpoint: String,
                @RequestParam model: String, @RequestParam file: String?, @RequestParam createdAt: Long,
                @RequestBody body: ByteArray, @RequestParam keyId: UUID, @RequestParam gatewayInstance: String, @RequestParam(required=false) rateEstimate: Long?=null): WalletReservation.Grant {
        credentials.gateway(request)
        return tasks.prepare(id, attempt, owner, api, endpoint, model, file, createdAt, body, keyId, gatewayInstance,rateEstimate)
    }

    @ExceptionHandler(TaskConcurrencyDenied::class)
    fun capacityDenied(error: TaskConcurrencyDenied) = ResponseEntity.status(error.statusCode)
        .header(TaskSubmission.ADMISSION_DENIED, error.scope).build<Void>()

    @ExceptionHandler(TaskSpendingDenied::class)
    private fun rejected(error: TaskSpendingDenied) = ResponseEntity.status(error.failure.statusCode)
        .header(TaskSubmission.ADMISSION_DENIED, "SPENDING").build<Void>()

    @PostMapping("/internal/task-submissions/{id}/dispatch")
    fun dispatch(request: HttpServletRequest, @PathVariable id: UUID, @RequestParam expectedAttempt: UUID,
                 @RequestParam attempt: UUID): Boolean {
        credentials.gateway(request)
        return tasks.dispatch(id, expectedAttempt, attempt)
    }

    @GetMapping("/internal/task-submissions/{id}/body", produces = [MediaType.APPLICATION_OCTET_STREAM_VALUE])
    fun body(request: HttpServletRequest, @PathVariable id: UUID): ByteArray {
        credentials.gateway(request)
        return tasks.body(id)
    }

    @PutMapping("/internal/task-submissions/{id}/trace")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun remember(request: HttpServletRequest, @PathVariable id: UUID, @RequestParam attempt: UUID, @RequestParam owner: UUID,
                 @RequestParam endpoint: String, @RequestParam api: String, @RequestParam model: String, @RequestBody trace: ProviderTaskTrace) {
        credentials.gateway(request)
        tasks.remember(id, attempt, owner, endpoint, api, model, trace)
    }

    @PostMapping("/internal/task-submissions/claim")
    fun claim(request: HttpServletRequest, @RequestBody endpoints: Set<String>): List<TaskSubmission> {
        credentials.gateway(request)
        return tasks.claim(endpoints)
    }

    @PostMapping("/internal/task-submissions/{id}/result")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun result(request: HttpServletRequest, @PathVariable id: UUID, @RequestBody result: SubmissionResult) {
        credentials.gateway(request)
        tasks.result(id, result)
    }
}
