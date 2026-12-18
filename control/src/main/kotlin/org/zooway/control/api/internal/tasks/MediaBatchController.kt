package org.zooway.control.api.internal.tasks

import org.zooway.common.media.MediaBatch
import org.zooway.common.billing.WalletReservation
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.batch.MediaBatchService
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*
import tools.jackson.databind.node.ObjectNode

@RestController
@RequestMapping("/internal/media-batches")
internal class MediaBatchController(
    private val credentials: AccountCredentialsService,
    private val batches: MediaBatchService,
) {
    @PostMapping("/teams/{team}")
    fun create(request: HttpServletRequest, @PathVariable team: UUID, @RequestBody batch: MediaBatch.Submission<ObjectNode>): Map<String, Any> {
        credentials.gateway(request)
        return batches.create(team, batch)
    }

    @GetMapping("/teams/{team}")
    fun list(request: HttpServletRequest, @PathVariable team: UUID, @RequestParam(defaultValue = "25") limit: Int,
             @RequestParam(required = false) after: UUID?): List<Map<String, Any?>> {
        credentials.gateway(request)
        return batches.list(team, limit, after)
    }

    @GetMapping("/teams/{team}/{batch}")
    fun batch(request: HttpServletRequest, @PathVariable team: UUID, @PathVariable batch: UUID): Map<String, Any> {
        credentials.gateway(request)
        return batches.batch(team, batch)
    }

    @GetMapping("/teams/{team}/{batch}/items/{item}")
    fun item(request: HttpServletRequest, @PathVariable team: UUID, @PathVariable batch: UUID, @PathVariable item: UUID): Map<String, Any?> {
        credentials.gateway(request)
        return batches.item(team, batch, item)
    }

    @PostMapping("/claim")
    fun claim(request: HttpServletRequest, @RequestParam leaseMs: Long): MediaBatch.Work<ObjectNode>? {
        credentials.gateway(request)
        return batches.claim(leaseMs)
    }

    @PutMapping("/items/{item}/defer")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun defer(request: HttpServletRequest, @PathVariable item: UUID, @RequestParam attempt: UUID) {
        credentials.gateway(request)
        batches.defer(item, attempt)
    }

    @PostMapping("/items/{item}/dispatch")
    fun dispatch(request: HttpServletRequest, @PathVariable item: UUID, @RequestParam attempt: UUID,
                 @RequestBody input: WalletReservation.Request): WalletReservation.Grant {
        credentials.gateway(request)
        return batches.dispatchSync(item, attempt, input)
    }

    @PutMapping("/items/{item}/result")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun finish(request: HttpServletRequest, @PathVariable item: UUID, @RequestBody done: MediaBatch.Completion<ObjectNode>) {
        credentials.gateway(request)
        batches.finish(item, done)
    }
}
