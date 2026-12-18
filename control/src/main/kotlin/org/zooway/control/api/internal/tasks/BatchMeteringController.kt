package org.zooway.control.api.internal.tasks

import org.zooway.common.billing.BatchMeterJob
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.batch.BatchCounts
import org.zooway.control.batch.BatchMeteringService
import org.zooway.control.batch.BatchRows
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/internal/batch-meter")
internal class BatchMeteringController(private val credentials: AccountCredentialsService, private val metering: BatchMeteringService) {
    @PostMapping("/claim")
    fun claim(request: HttpServletRequest, @RequestBody endpoints: Set<String>): List<BatchMeterJob> {
        credentials.gateway(request)
        return metering.claim(endpoints)
    }

    @PostMapping("/{id}/items")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun import(request: HttpServletRequest, @PathVariable id: String, @RequestBody rows: BatchRows) {
        credentials.gateway(request)
        metering.importItems(id, rows)
    }

    @PostMapping("/{id}/finish")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun finish(request: HttpServletRequest, @PathVariable id: String, @RequestBody counts: BatchCounts) {
        credentials.gateway(request)
        metering.finish(id, counts)
    }

    @PostMapping("/{id}/observed")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun observed(request: HttpServletRequest, @PathVariable id: String, @RequestBody observation: Map<String, String>) {
        credentials.gateway(request)
        metering.observed(id, observation["status"])
    }

    @PostMapping("/{id}/later")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun later(request: HttpServletRequest, @PathVariable id: String, @RequestBody(required = false) observed: Map<String, String>?) {
        credentials.gateway(request)
        metering.later(id, observed?.get("status"))
    }
}
