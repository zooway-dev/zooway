package org.zooway.control.api.internal.tasks

import org.zooway.common.billing.MediaMeterJob
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.tasks.metering.MediaMeterService
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*
import tools.jackson.databind.JsonNode

@RestController
@RequestMapping("/internal/accounts/media-meter")
internal class MediaMeterController(
    private val credentials: AccountCredentialsService,
    private val metering: MediaMeterService,
) {
    @PostMapping("/claim")
    fun claim(request: HttpServletRequest, @RequestBody endpoints: Set<String>): List<MediaMeterJob> {
        credentials.gateway(request)
        return metering.claim(endpoints)
    }

    @PostMapping("/{id}/complete")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun complete(request: HttpServletRequest, @PathVariable id: String, @RequestBody event: JsonNode) {
        credentials.gateway(request)
        metering.complete(id, event)
    }
}
