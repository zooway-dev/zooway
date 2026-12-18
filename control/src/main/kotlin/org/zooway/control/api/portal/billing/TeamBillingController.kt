package org.zooway.control.api.portal.billing

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.billing.reports.BillingReportQuery
import org.zooway.control.http.HistoryWindow
import org.zooway.control.http.response.FinancialResponse
import jakarta.servlet.http.HttpServletRequest
import java.time.Instant
import java.util.UUID
import org.springframework.web.bind.annotation.*

@RestController
@FinancialResponse
internal class TeamBillingController(
    private val credentials: AccountCredentialsService,
    private val reports: BillingReportQuery,
) {
    @GetMapping("/account/teams/{team}/billing/statement")
    fun statement(request: HttpServletRequest, @PathVariable team: UUID, @RequestParam from: Instant?, @RequestParam to: Instant?): Map<String, Any> {
        reports.requireMember(credentials.user(request), team)
        val window = HistoryWindow.require(from,to)
        return reports.statement(team, window.from, window.to)
    }

    @GetMapping("/account/teams/{team}/billing/requests/{requestId}")
    fun receipt(request: HttpServletRequest, @PathVariable team: UUID, @PathVariable requestId: String) =
        reports.receipt(credentials.user(request), team, requestId)

    @GetMapping("/account/teams/{team}/billing/requests")
    fun requests(request: HttpServletRequest, @PathVariable team: UUID, @RequestParam from: Instant?, @RequestParam to: Instant?,
                 @RequestParam(defaultValue = "50") limit: Int, @RequestParam(defaultValue = "0") offset: Int): List<Map<String, Any?>> {
        reports.requireMember(credentials.user(request), team)
        val window = HistoryWindow.require(from,to)
        return reports.teamRequests(team, window.from, window.to, limit, offset)
    }
}
