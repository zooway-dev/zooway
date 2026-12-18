package org.zooway.control.api.internal.routing

import org.zooway.common.concurrency.ProviderConcurrency.*
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.providerconcurrency.ProviderConcurrencyService
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/internal/provider-concurrency")
internal class ProviderConcurrencyController(
    private val credentials: AccountCredentialsService,
    private val allocator: ProviderConcurrencyService,
) {
    @PostMapping("/refresh")
    fun refresh(request: HttpServletRequest, @RequestBody body: Refresh): Snapshot {
        credentials.gateway(request)
        return allocator.refresh(body)
    }

    @PostMapping("/grants")
    fun grant(request: HttpServletRequest, @RequestBody body: Grant): Reply {
        credentials.gateway(request)
        return allocator.grant(body)
    }
}
