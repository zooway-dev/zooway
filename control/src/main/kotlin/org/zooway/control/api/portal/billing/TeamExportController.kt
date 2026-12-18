package org.zooway.control.api.portal.billing

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.billing.export.TeamFinancialExport
import org.zooway.control.billing.reports.BillingReportQuery
import org.zooway.control.http.HistoryWindow
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.time.Instant
import java.util.UUID
import org.springframework.web.bind.annotation.*

@RestController
internal class TeamExportController(private val credentials: AccountCredentialsService, private val bills: BillingReportQuery,
                                    private val exports: TeamFinancialExport) {
    @GetMapping("/account/teams/{team}/billing/requests/export")
    fun requests(request: HttpServletRequest, response: HttpServletResponse, @PathVariable team: UUID,
                 @RequestParam from: Instant?, @RequestParam to: Instant?) =
        exports.teamRequests(HistoryWindow.require(from, to), team, response) {
            bills.requireMember(credentials.user(request), team)
        }

    @GetMapping("/account/teams/{team}/wallet/entries/export")
    fun entries(request: HttpServletRequest, response: HttpServletResponse, @PathVariable team: UUID,
                @RequestParam from: Instant?, @RequestParam to: Instant?) =
        exports.walletEntries(HistoryWindow.require(from, to), team, response) {
            bills.requireMember(credentials.user(request), team)
        }
}
