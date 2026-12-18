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
    @GetMapping("/admin/billing/requests")
    fun bills(request: HttpServletRequest,@RequestParam teamId: UUID?,@RequestParam from: Instant?,@RequestParam to: Instant?,
              @RequestParam status: String?,@RequestParam(defaultValue="1") page: Int,@RequestParam(defaultValue="50") size: Int): Map<String,Any?> {
        credentials.admin(request)
        return bills.bills(teamId, HistoryWindow.require(from,to), status, page, size)
    }
}
