package org.zooway.control.api.admin.observability

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.observability.inference.InferenceFacade
import org.zooway.control.observability.inference.InferenceRecordService
import jakarta.servlet.http.HttpServletRequest
import java.time.Instant
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
internal class InferenceController(
    private val credentials: AccountCredentialsService,
    private val records: InferenceRecordService,
    private val inference: InferenceFacade,
) {
    @GetMapping("/admin/observability/requests")
    fun requests(request: HttpServletRequest, @RequestParam(defaultValue = "1") page: Int, @RequestParam(defaultValue = "25") size: Int,
                 @RequestParam(required = false) from: Instant?, @RequestParam(required = false) to: Instant?,
                 @RequestParam(defaultValue = "false") includeEvents: Boolean, @RequestParam params: Map<String, String>): ResponseEntity<*> {
        credentials.admin(request)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(inference.requests(page, size, from, to, includeEvents, params) {
            credentials.verifyOperatorRead(request,"/admin/observability/requests")
        })
    }

    @GetMapping("/admin/observability/requests/{requestId}/inference")
    fun request(request: HttpServletRequest, @PathVariable requestId: String,
                @RequestParam(defaultValue = "0") after: String, @RequestParam(defaultValue = "256") limit: Int): ResponseEntity<*> {
        credentials.admin(request)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(records.page(requestId, after, limit).also {
            credentials.verifyOperatorRead(request,"/admin/observability/requests/{requestId}/inference")
        })
    }
}
