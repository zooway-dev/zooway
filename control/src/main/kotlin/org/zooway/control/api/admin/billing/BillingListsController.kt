package org.zooway.control.api.admin.billing

import org.zooway.control.http.HistoryWindow
import org.zooway.control.http.response.FinancialResponse
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.reporting.BillDirectoryQuery
import jakarta.servlet.http.HttpServletRequest
import java.time.Instant
import java.util.UUID
import org.springframework.web.bind.annotation.*

@RestController
@FinancialResponse
internal class BillingListsController(
    private val credentials: AccountCredentialsService,
    private val bills: BillDirectoryQuery,
) {
    @GetMapping("/admin/billing/recharge/first-paid-usage")
    fun firstPaidUsage(request: HttpServletRequest, @RequestParam publicModel: String): Map<String,Any?> {
        credentials.admin(request)
        return bills.firstPaidUsage(publicModel)
    }

    @GetMapping("/admin/billing/requests")
    fun bills(request: HttpServletRequest, @RequestParam teamId: UUID?, @RequestParam from: Instant?, @RequestParam to: Instant?,
              @RequestParam status: String?, @RequestParam(defaultValue="1") page: Int, @RequestParam(defaultValue="50") size: Int,
              @RequestParam publicModel: String? = null, @RequestParam protocol: String? = null,
              @RequestParam endpointId: String? = null, @RequestParam credentialKind: String? = null,
              @RequestParam(defaultValue="false") pendingOnly: Boolean = false,
              @RequestParam memberId: UUID? = null, @RequestParam lossEndpoint: String? = null,
              @RequestParam lossCurrency: String? = null): Map<String,Any?> {
        credentials.admin(request)
        if (memberId != null) credentials.verifyOperatorRead(request, "/admin/accounts/teams")
        if (lossEndpoint != null || lossCurrency != null) credentials.verifyOperatorRead(request, "/admin/billing/recharge/orders")
        val window = if (pendingOnly && from == null && to == null) null else HistoryWindow.require(from,to)
        return bills.bills(teamId, window, status, page, size, publicModel, protocol, endpointId, credentialKind,
            pendingOnly, memberId, lossEndpoint, lossCurrency)
    }
}
