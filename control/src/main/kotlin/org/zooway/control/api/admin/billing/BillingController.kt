package org.zooway.control.api.admin.billing

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.accounts.operator
import org.zooway.control.billing.Adjustment
import org.zooway.control.billing.SupplierStatement
import org.zooway.control.billing.reports.BillingReportQuery
import org.zooway.control.billing.reports.SupplierStatementService
import org.zooway.control.billing.settlement.BillingLedgerService
import org.zooway.control.events.id
import org.zooway.control.http.response.FinancialResponse
import org.zooway.control.http.response.JdbcColumns
import jakarta.servlet.http.HttpServletRequest
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
@FinancialResponse
internal class BillingController(
    private val credentials: AccountCredentialsService,
    private val reports: BillingReportQuery,
    private val statements: SupplierStatementService,
    private val ledger: BillingLedgerService,
) {
    @GetMapping("/admin/billing/requests/{id}")
    @JdbcColumns
    fun detail(request: HttpServletRequest, @PathVariable id: String): Map<String, Any?> {
        credentials.admin(request)
        return reports.request(id)
    }

    @GetMapping("/admin/billing/pending")
    @JdbcColumns
    fun pending(request: HttpServletRequest, @RequestParam(defaultValue = "50") limit: Int,
                @RequestParam(defaultValue = "0") offset: Int): List<Map<String, Any?>> {
        credentials.admin(request)
        return reports.pending(limit, offset)
    }

    @GetMapping("/admin/billing/pending", params=["page"])
    fun pendingPage(request: HttpServletRequest, @RequestParam page: Int, @RequestParam(defaultValue="50") size: Int): Map<String, Any> {
        credentials.admin(request)
        return reports.pendingPage(page, size)
    }

    @GetMapping("/admin/billing/native-usage")
    @JdbcColumns
    fun nativeUsage(request: HttpServletRequest, @RequestParam endpointId: String?, @RequestParam(defaultValue = "50") limit: Int,
                    @RequestParam(defaultValue = "0") offset: Int, @RequestParam requestId: String?,
                    @RequestParam from: Instant?, @RequestParam to: Instant?): List<Map<String, Any?>> {
        credentials.admin(request)
        return reports.nativeUsage(endpointId, limit, offset, requestId,from,to)
    }

    @PostMapping("/admin/billing/reconciliation")
    fun reconcile(request: HttpServletRequest, @RequestBody statement: SupplierStatement): Map<String, Any?> {
        credentials.admin(request)
        return reports.compare(statement)
    }

    @PutMapping("/admin/billing/supplier-statements")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun recordSupplier(request: HttpServletRequest, @RequestParam reference: String, @RequestBody statement: SupplierStatement) {
        credentials.admin(request)
        statements.recordSupplier(reference, statement,request.operator().userId)
    }

    @GetMapping("/admin/billing/supplier-statements")
    fun supplier(request: HttpServletRequest, @RequestParam endpointId: String, @RequestParam reference: String): Map<String, Any?> {
        credentials.admin(request)
        return reports.supplier(endpointId, reference)
    }

    @PostMapping("/admin/billing/requests/{id}/recheck")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun recheck(request: HttpServletRequest, @PathVariable id: String) {
        credentials.admin(request)
        ledger.recheck(id)
    }

    @PutMapping("/admin/billing/requests/{id}/adjustments/{adjustment}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun adjust(request: HttpServletRequest, @PathVariable id: String, @PathVariable adjustment: UUID, @RequestBody input: Adjustment) {
        credentials.admin(request)
        ledger.adjust(id, adjustment, input, request.operator().userId)
    }
}
