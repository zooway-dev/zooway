package org.zooway.control.api.admin.routing

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.observability.traffic.CustomerRateHistoryQuery
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.*
import java.time.Instant
import java.util.UUID

@RestController
internal class CustomerRateHistoryController(private val credentials: AccountCredentialsService, private val history: CustomerRateHistoryQuery) {
    @GetMapping("/admin/analytics/customer-rates/{keyId}")
    fun history(request: HttpServletRequest, @PathVariable keyId: UUID, @RequestParam(required=false) from: Instant?,
                @RequestParam(required=false) to: Instant?): Map<String,Any> {
        credentials.admin(request)
        return history.forKey(keyId,from,to)
    }
}
