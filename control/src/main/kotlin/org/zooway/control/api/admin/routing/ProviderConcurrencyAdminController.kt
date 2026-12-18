package org.zooway.control.api.admin.routing

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.providerconcurrency.ProviderConcurrencyConfig
import org.zooway.control.providerconcurrency.ProviderPoolService
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/admin/provider-concurrency")
internal class ProviderConcurrencyAdminController(
    private val credentials: AccountCredentialsService,
    private val pools: ProviderPoolService,
) {
    @GetMapping
    fun list(request: HttpServletRequest): Map<String, ProviderConcurrencyConfig> {
        credentials.admin(request)
        return pools.list()
    }

    @PutMapping("/{providerConcurrencyKey}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun save(request: HttpServletRequest, @PathVariable providerConcurrencyKey: String, @RequestBody config: ProviderConcurrencyConfig) {
        credentials.admin(request)
        pools.save(providerConcurrencyKey, config)
    }

    @DeleteMapping("/{providerConcurrencyKey}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun remove(request: HttpServletRequest, @PathVariable providerConcurrencyKey: String) {
        credentials.admin(request)
        pools.remove(providerConcurrencyKey)
    }
}
