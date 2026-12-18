package org.zooway.control.api.internal.billing

import org.zooway.common.billing.PrepaidLease
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.billing.lease.LeaseReturnService
import org.zooway.control.billing.lease.PrepaidLeaseService
import org.zooway.control.billing.wallet.WalletReserveGate
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.*

@RestController
internal class PrepaidLeaseController(private val credentials: AccountCredentialsService, private val gate: WalletReserveGate,
                                     private val leases: PrepaidLeaseService, private val returns: LeaseReturnService) {
    @PostMapping("/internal/billing/wallet/leases/acquire")
    fun acquire(request: HttpServletRequest, @RequestBody input: PrepaidLease.Acquire): PrepaidLease.Grant {
        credentials.gateway(request)
        return gate.run { leases.acquire(input) }
    }

    @PostMapping("/internal/billing/wallet/leases/heartbeat")
    fun heartbeat(request: HttpServletRequest, @RequestBody input: PrepaidLease.Heartbeat): PrepaidLease.HeartbeatReply {
        credentials.gateway(request)
        return returns.heartbeat(input)
    }
}
