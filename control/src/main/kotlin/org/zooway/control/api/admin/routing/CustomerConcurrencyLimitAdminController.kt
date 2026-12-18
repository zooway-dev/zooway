package org.zooway.control.api.admin.routing

import org.zooway.common.concurrency.CustomerConcurrencyLimit
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.customerconcurrency.CustomerConcurrencyLimitConfig
import org.zooway.control.customerconcurrency.CustomerLimitService
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/admin/accounts/customer-concurrency-limits")
internal class CustomerConcurrencyLimitAdminController(
    private val credentials: AccountCredentialsService,
    private val limits: CustomerLimitService,
) {
    @GetMapping
    fun list(request: HttpServletRequest): List<CustomerConcurrencyLimit> {
        credentials.admin(request)
        return limits.list()
    }

    @PutMapping("/{ruleId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun save(request: HttpServletRequest, @PathVariable ruleId: UUID, @RequestBody config: CustomerConcurrencyLimitConfig) {
        credentials.admin(request)
        limits.save(ruleId, config)
    }

    @DeleteMapping("/{ruleId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun remove(request: HttpServletRequest, @PathVariable ruleId: UUID) {
        credentials.admin(request)
        limits.remove(ruleId)
    }
}
