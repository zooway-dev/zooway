package org.zooway.control.api.portal.billing

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.billing.reports.PostpaidBalance
import org.zooway.control.billing.reports.TeamBillingQuery
import org.zooway.control.billing.reports.reservationWindow
import org.zooway.control.http.HistoryWindow
import org.zooway.control.http.response.FinancialResponse
import jakarta.servlet.http.HttpServletRequest
import java.time.Instant
import java.util.UUID
import org.springframework.web.bind.annotation.*

@RestController
@FinancialResponse
internal class TeamBillingListsController(
    private val credentials: AccountCredentialsService,
    private val bills: TeamBillingQuery,
) {
    @GetMapping("/account/teams/{team}/wallet/postpaid")
    fun postpaid(request: HttpServletRequest, @PathVariable team: UUID): List<PostpaidBalance> =
        bills.postpaid(credentials.user(request), team)

    @GetMapping("/account/teams/{team}/wallet/entries", params=["page"])
    fun entries(request: HttpServletRequest,@PathVariable team: UUID,@RequestParam page: Int,@RequestParam(defaultValue="50") size: Int,
                @RequestParam from: Instant?, @RequestParam to: Instant?): Map<String,Any?> =
        bills.entries(credentials.user(request), team, page, size, HistoryWindow.require(from,to))

    @GetMapping("/account/teams/{team}/wallet/reservations", params=["page"])
    fun reservations(request: HttpServletRequest,@PathVariable team: UUID,@RequestParam state: String?,@RequestParam page: Int,@RequestParam(defaultValue="50") size: Int,
                     @RequestParam from: Instant?, @RequestParam to: Instant?): Map<String,Any?> =
        bills.reservations(credentials.user(request), team, state, page, size, reservationWindow(state,from,to))

    @GetMapping("/account/teams/{team}/billing/requests", params=["page"])
    fun teamRequests(request: HttpServletRequest,@PathVariable team: UUID,@RequestParam from: Instant?,@RequestParam to: Instant?,
                     @RequestParam page: Int,@RequestParam(defaultValue="50") size: Int): Map<String,Any?> {
        val user = credentials.user(request)
        val window = HistoryWindow.require(from,to)
        return bills.teamRequests(user,team,window.from,window.to,page,size)
    }
}
