package org.zooway.control.api.admin.billing

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.accounts.operator
import org.zooway.control.billing.reports.PostpaidBalance
import org.zooway.control.billing.reports.PostpaidQuery
import org.zooway.control.billing.reports.WalletHistoryQuery
import org.zooway.control.billing.reports.reservationWindow
import org.zooway.control.billing.wallet.BillingAlertQuery
import org.zooway.control.billing.wallet.BillingAlertSnapshot
import org.zooway.control.billing.wallet.WalletAdmissionService
import org.zooway.control.billing.wallet.WalletDecision
import org.zooway.control.billing.wallet.WalletFunding
import org.zooway.control.billing.wallet.WalletFundingService
import org.zooway.control.billing.wallet.WalletTerms
import org.zooway.control.billing.wallet.WalletView
import org.zooway.control.events.id
import org.zooway.control.http.HistoryWindow
import org.zooway.control.http.response.FinancialResponse
import org.zooway.control.http.response.JdbcColumns
import jakarta.servlet.http.HttpServletRequest
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
@FinancialResponse
internal class WalletController(
    private val credentials: AccountCredentialsService,
    private val wallets: WalletFundingService,
    private val admission: WalletAdmissionService,
    private val history: WalletHistoryQuery,
    private val alerts: BillingAlertQuery,
    private val postpaid: PostpaidQuery,
) {
    @GetMapping("/admin/billing/wallets/{team}/postpaid")
    fun postpaid(request: HttpServletRequest, @PathVariable team: UUID): List<PostpaidBalance> {
        credentials.admin(request)
        return postpaid.totals(team)
    }

    @GetMapping("/admin/billing/alerts")
    fun alerts(request: HttpServletRequest, @RequestParam(defaultValue = "50") limit: Int,
               @RequestParam(defaultValue = "0") offset: Int): BillingAlertSnapshot {
        credentials.admin(request)
        return alerts.snapshot(limit, offset)
    }

    @PutMapping("/admin/billing/wallets/{team}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun configure(request: HttpServletRequest, @PathVariable team: UUID, @RequestBody input: WalletTerms) {
        credentials.admin(request)
        wallets.configure(team, input.billingMode, input.currency,input.creditLimit,input.prepaidReserveMode)
    }

    @PutMapping("/admin/billing/wallets/{team}/entries/{reference}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun fund(request: HttpServletRequest, @PathVariable team: UUID, @PathVariable reference: UUID, @RequestBody input: WalletFunding) {
        credentials.admin(request)
        wallets.fund(team, reference, input,request.operator().userId)
    }

    @PutMapping("/admin/billing/wallets/{team}/receipts/{reference}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun receipt(request: HttpServletRequest, @PathVariable team: UUID, @PathVariable reference: UUID, @RequestBody input: WalletFunding) {
        credentials.admin(request)
        wallets.creditReceipt(team,reference,input,request.operator().userId)
    }

    @PutMapping("/admin/billing/wallets/{team}/reservations/{id}/release")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun resolve(request: HttpServletRequest, @PathVariable team: UUID, @PathVariable id: String, @RequestBody input: WalletDecision) {
        credentials.admin(request)
        admission.operatorRelease(team, id, input.reason)
    }

    @GetMapping("/admin/billing/wallets/{team}")
    fun adminWallet(request: HttpServletRequest, @PathVariable team: UUID): WalletView {
        credentials.admin(request)
        return wallets.view(team).forDisplay()
    }

    @GetMapping("/admin/billing/wallets/{team}/entries")
    @JdbcColumns
    fun adminEntries(request: HttpServletRequest, @PathVariable team: UUID, @RequestParam(defaultValue = "50") limit: Int,
                     @RequestParam(defaultValue = "0") offset: Int, @RequestParam from: Instant?, @RequestParam to: Instant?): List<Map<String, Any?>> {
        credentials.admin(request)
        return history.entries(team, limit, offset, HistoryWindow.require(from,to))
    }

    @GetMapping("/admin/billing/wallets/{team}/reservations")
    @JdbcColumns
    fun reservations(request: HttpServletRequest, @PathVariable team: UUID, @RequestParam state: String?,
                     @RequestParam(defaultValue = "50") limit: Int, @RequestParam(defaultValue = "0") offset: Int,
                     @RequestParam from: Instant?, @RequestParam to: Instant?): List<Map<String, Any?>> {
        credentials.admin(request)
        return history.reservations(team, state, limit, offset, reservationWindow(state,from,to))
    }
}
