package org.zooway.control.api.internal.routing

import org.zooway.common.routing.ChannelRouting.*
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.http.badInput
import org.zooway.control.routing.ChannelHealthService
import org.zooway.control.routing.ChannelRoutingService
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/internal/routing")
internal class ChannelRoutingController(
    private val credentials: AccountCredentialsService,
    private val health: ChannelHealthService,
    private val metrics: ChannelRoutingService,
) {
    @GetMapping("/view")
    fun view(request: HttpServletRequest): View {
        credentials.gateway(request)
        return health.view()
    }

    @PostMapping("/faults")
    fun faults(request: HttpServletRequest, @RequestBody batch: List<Fault>) {
        credentials.gateway(request)
        if (batch.size !in 1..256 || batch.any { it.scope() == null || it.scope().length !in 1..64 || it.epoch() < 0 || it.sample() == null ||
            it.cause() !in setOf(Cause.CREDENTIAL, Cause.BILLING, Cause.PERMISSION, Cause.RATE_LIMIT, Cause.SERVER) })
            badInput("Invalid channel observations")
        health.report(batch)
    }

    @PostMapping("/claim")
    fun claim(request: HttpServletRequest, @RequestBody claim: Claim): Lease {
        credentials.gateway(request)
        if (claim.token() == null || claim.token() == UUID(0, 0) || claim.remainingMs() !in 1..305_000) badInput("Invalid channel probe")
        return health.claim(claim)
    }

    @PostMapping("/complete/{token}")
    fun finish(request: HttpServletRequest, @PathVariable token: UUID) {
        credentials.gateway(request)
        metrics.finish(token)
    }

    @PostMapping("/metrics")
    fun metrics(request: HttpServletRequest, @RequestBody query: QuoteRequest): Metrics {
        credentials.gateway(request)
        return metrics.metrics(query)
    }
}
