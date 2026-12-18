package org.zooway.control.api.internal.routing

import org.zooway.common.concurrency.CustomerConcurrency.*
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.customerconcurrency.CustomerConcurrencyService
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/internal/customer-concurrency")
internal class CustomerConcurrencyController(
    private val credentials: AccountCredentialsService,
    private val allocator: CustomerConcurrencyService,
) {
    @PostMapping("/acquire")
    fun acquire(request: HttpServletRequest, @RequestBody acquire: Acquire): Reply {
        credentials.gateway(request)
        return allocator.acquire(acquire)
    }

    @PostMapping("/release")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun release(request: HttpServletRequest, @RequestBody release: Release) {
        credentials.gateway(request)
        allocator.release(release)
    }

    @PostMapping("/usage")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun report(request: HttpServletRequest, @RequestBody sample: UsageSample) {
        credentials.gateway(request)
        allocator.report(sample)
    }
}
