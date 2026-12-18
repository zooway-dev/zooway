package org.zooway.control.api.admin.billing

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.billing.reports.CostSelection
import org.zooway.control.http.HistoryWindow
import org.zooway.control.http.response.FinancialResponse
import org.zooway.control.reporting.OperationsReportFacade
import jakarta.servlet.http.HttpServletRequest
import java.time.Instant
import java.util.UUID
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@FinancialResponse
internal class CostAnalyticsController(private val credentials: AccountCredentialsService, private val reports: OperationsReportFacade) {
    @GetMapping("/admin/analytics/cost")
    fun read(request: HttpServletRequest,@RequestParam(defaultValue="7d") range: String,@RequestParam tier: String?,
             @RequestParam billingMode: String?,@RequestParam(defaultValue="CNY") currency: String,
             @RequestParam(required=false) orgTeamId: UUID? = null, @RequestParam teamId: UUID? = null,
             @RequestParam publicModel: String? = null, @RequestParam keyTag: String? = null,
             @RequestParam from: Instant? = null, @RequestParam to: Instant? = null): Map<String,Any?> {
        credentials.admin(request)
        val window = if (from == null && to == null) null else HistoryWindow.require(from, to)
        return reports.costs(range,tier,billingMode,currency,orgTeamId,CostSelection(teamId,publicModel,keyTag,window))
    }
}
