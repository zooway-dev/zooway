package org.zooway.control.api.admin.billing

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.batch.BatchReconciliationService
import org.zooway.control.http.response.JdbcColumns
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
internal class BatchReconciliationController(
    private val credentials: AccountCredentialsService,
    private val reconciliation: BatchReconciliationService,
) {
    @GetMapping("/admin/billing/batches/{id}")
    @JdbcColumns
    fun lookup(request: HttpServletRequest, @PathVariable id: String): Map<String, Any?> {
        credentials.admin(request)
        return reconciliation.lookup(id)
    }

    @PostMapping("/admin/billing/batches/{id}/recheck")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun recheck(request: HttpServletRequest, @PathVariable id: String) {
        credentials.admin(request)
        reconciliation.recheck(id)
    }
}
