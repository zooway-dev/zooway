package org.zooway.control.api.admin.billing

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.billing.reports.CostSelection
import org.zooway.control.http.HistoryWindow
import org.zooway.control.reporting.OperationsReportFacade
import org.zooway.control.reporting.export.FinancialExport
import org.zooway.control.reporting.export.FinancialExportService
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.time.Instant
import java.util.UUID
import org.springframework.web.bind.annotation.*

@RestController
internal class FinancialExportController(private val credentials: AccountCredentialsService, private val exports: FinancialExportService,
                                         private val reports: OperationsReportFacade) {
    @GetMapping("/admin/analytics/cost/keys/export")
    fun keys(request: HttpServletRequest, response: HttpServletResponse, @RequestParam from: Instant?, @RequestParam to: Instant?,
             @RequestParam teamId: UUID?, @RequestParam orgTeamId: UUID?, @RequestParam publicModel: String?,
             @RequestParam keyTag: String?, @RequestParam tier: String?, @RequestParam billingMode: String?,
             @RequestParam(defaultValue="CNY") currency: String) {
        val selection = CostSelection(teamId, publicModel, keyTag, HistoryWindow.require(from, to))
        exports.costKeys(response, { credentials.verifyOperatorRead(request, "/admin/analytics/cost/keys/export") }) {
            reports.costs("absolute", tier, billingMode, currency, orgTeamId, selection)
        }
    }

    @GetMapping("/admin/billing/requests/export")
    fun requests(request: HttpServletRequest, response: HttpServletResponse, @RequestParam from: Instant?, @RequestParam to: Instant?,
                 @RequestParam teamId: UUID?, @RequestParam status: String?) =
        exports.download(FinancialExport.ADMIN_REQUESTS, HistoryWindow.require(from, to), teamId, response, status) {
            credentials.verifyOperatorRead(request, "/admin/billing/requests/export")
        }

    @GetMapping("/admin/billing/recharge/orders/export")
    fun orders(request: HttpServletRequest, response: HttpServletResponse, @RequestParam from: Instant?, @RequestParam to: Instant?,
               @RequestParam teamId: UUID?, @RequestParam status: String?, @RequestParam channel: String?) =
        exports.download(FinancialExport.ORDERS, HistoryWindow.require(from, to), teamId, response, status, channel) {
            credentials.verifyOperatorRead(request, "/admin/billing/recharge/orders/export")
        }
}
