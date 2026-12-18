package org.zooway.control.api.admin.observability

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.reporting.OperationsReportFacade
import org.zooway.control.http.HistoryWindow
import jakarta.servlet.http.HttpServletRequest
import java.time.Instant
import org.springframework.web.bind.annotation.*

@RestController
internal class TrafficController(
    private val credentials: AccountCredentialsService,
    private val reports: OperationsReportFacade,
) {
    @GetMapping("/admin/analytics/overview")
    fun admin(request: HttpServletRequest, @RequestParam params: Map<String, String>,
              @RequestParam from: Instant?, @RequestParam to: Instant?): Map<String, Any> {
        credentials.admin(request)
        return reports.traffic(params, HistoryWindow.observation(from, to))
    }
}
