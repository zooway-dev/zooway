package org.zooway.control.api.internal.billing

import org.zooway.common.billing.RealtimeFunding
import org.zooway.common.billing.WalletReservation
import org.zooway.control.accounts.CatalogTokens
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.billing.realtime.RealtimeWalletFacade
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
internal class RealtimeWalletController(
    private val credentials: AccountCredentialsService,
    private val tokens: CatalogTokens,
    private val wallet: RealtimeWalletFacade,
) {
    @PostMapping("/internal/billing/realtime/open")
    fun open(request: HttpServletRequest, @RequestBody session: RealtimeFunding): WalletReservation.Grant {
        credentials.gateway(request)
        return wallet.open(session)
    }

    @PostMapping("/internal/billing/realtime/arm/{firstRound}/{lastRound}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun arm(request: HttpServletRequest, @RequestBody s: RealtimeFunding, @PathVariable firstRound: Int, @PathVariable lastRound: Int) {
        tokens.service(request)
        wallet.arm(s, firstRound, lastRound)
    }

    /** Protocol received an ordered provider watermark proving these speculative VAD slots were unused. */
    @PostMapping("/internal/billing/realtime/unused/{round}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun unused(request: HttpServletRequest, @RequestBody s: RealtimeFunding, @PathVariable round: Int) {
        tokens.service(request)
        wallet.unused(s, round)
    }
}
