package org.zooway.control.api.internal.billing

import org.zooway.common.billing.WalletReservation
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.billing.lease.PrepaidLeaseService
import org.zooway.control.billing.lease.recallPending
import org.zooway.control.billing.wallet.WalletAdmissionService
import org.zooway.control.billing.wallet.WalletFundsUnavailable
import org.zooway.control.billing.wallet.WalletReserveGate
import org.zooway.control.http.badInput
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
internal class WalletAdmissionController(
    private val credentials: AccountCredentialsService,
    private val wallets: WalletAdmissionService,
    private val gate: WalletReserveGate,
    private val leases: PrepaidLeaseService,
) {
    @PostMapping("/internal/billing/wallet/reserve")
    fun reserve(request: HttpServletRequest, @RequestBody input: WalletReservation.Request): WalletReservation.Grant {
        credentials.gateway(request)
        return gate.run {
            try {
                wallets.reserve(input)
            } catch (error: WalletFundsUnavailable) {
                if (leases.requestRecall(input.teamId())) recallPending()
                throw error
            }
        }
    }

    @PostMapping("/internal/billing/wallet/reservations/{requestId}/release")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun release(request: HttpServletRequest, @PathVariable requestId: String, @RequestBody input: WalletReservation.Release) {
        credentials.gateway(request)
        wallets.releaseUndispatched(input.teamId() ?: badInput("Missing wallet team"), requestId)
    }
}
