package org.zooway.control.api.portal.billing

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.billing.reports.BillingReportQuery
import org.zooway.control.billing.reports.WalletHistoryQuery
import org.zooway.control.billing.reports.reservationWindow
import org.zooway.control.billing.wallet.WalletQuery
import org.zooway.control.billing.wallet.WalletView
import org.zooway.control.http.HistoryWindow
import org.zooway.control.http.response.FinancialResponse
import org.zooway.control.http.response.JdbcColumns
import jakarta.servlet.http.HttpServletRequest
import java.time.Instant
import java.util.UUID
import org.springframework.web.bind.annotation.*

@RestController
@FinancialResponse
internal class TeamWalletController(
    private val credentials: AccountCredentialsService,
    private val wallets: WalletQuery,
    private val history: WalletHistoryQuery,
    private val reports: BillingReportQuery,
) {
    @GetMapping("/account/teams/{team}/wallet")
    fun wallet(request: HttpServletRequest, @PathVariable team: UUID): WalletView {
        reports.requireMember(credentials.user(request), team)
        return wallets.view(team).forDisplay()
    }

    @GetMapping("/account/teams/{team}/wallet/entries")
    @JdbcColumns
    fun entries(request: HttpServletRequest, @PathVariable team: UUID, @RequestParam(defaultValue = "50") limit: Int,
                @RequestParam(defaultValue = "0") offset: Int,
                @RequestParam from: Instant?, @RequestParam to: Instant?): List<Map<String, Any?>> {
        reports.requireMember(credentials.user(request), team)
        return history.entries(team, limit, offset, HistoryWindow.require(from,to))
    }

    @GetMapping("/account/teams/{team}/wallet/reservations")
    @JdbcColumns
    fun teamReservations(request: HttpServletRequest, @PathVariable team: UUID, @RequestParam state: String?,
                         @RequestParam(defaultValue = "50") limit: Int, @RequestParam(defaultValue = "0") offset: Int,
                @RequestParam from: Instant?, @RequestParam to: Instant?): List<Map<String, Any?>> {
        reports.requireMember(credentials.user(request), team)
        return history.reservations(team, state, limit, offset, reservationWindow(state,from,to))
    }
}
