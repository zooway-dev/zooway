package org.zooway.control.api.admin.routing

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.accounts.store.RateLimits
import org.zooway.control.customerrate.CustomerRateRuleService
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/admin/accounts/teams/{team}")
internal class CustomerRateLimitAdminController(
    private val credentials: AccountCredentialsService,
    private val rates: CustomerRateRuleService,
) {
    @GetMapping("/customer-rate-limits", "/members/{member}/customer-rate-limits")
    fun get(request: HttpServletRequest, @PathVariable team: UUID, @PathVariable(required = false) member: UUID?): RateLimits {
        credentials.admin(request)
        return rates.get(team, member)
    }

    @PutMapping("/customer-rate-limits", "/members/{member}/customer-rate-limits")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun save(request: HttpServletRequest, @PathVariable team: UUID, @PathVariable(required = false) member: UUID?, @RequestBody patch: RateLimits) {
        credentials.admin(request)
        rates.save(team, member, patch)
    }
}
