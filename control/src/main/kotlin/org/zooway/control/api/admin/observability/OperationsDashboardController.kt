package org.zooway.control.api.admin.observability

import org.zooway.control.http.response.FinancialResponse
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.reporting.OperationsReportFacade
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@FinancialResponse
internal class OperationsDashboardController(
    private val credentials: AccountCredentialsService,
    private val dashboard: OperationsReportFacade,
) {
    @GetMapping("/admin/dashboard/summary")
    fun summary(request: HttpServletRequest): Map<String, Any> {
        credentials.admin(request)
        return dashboard.summary()
    }
}
