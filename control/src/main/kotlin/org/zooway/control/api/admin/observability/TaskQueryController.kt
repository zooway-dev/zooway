package org.zooway.control.api.admin.observability

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.accounts.operator
import org.zooway.control.http.forbidden
import org.zooway.control.http.response.JdbcColumns
import org.zooway.control.tasks.TaskQuery
import jakarta.servlet.http.HttpServletRequest
import org.zooway.control.http.HistoryWindow
import java.time.Instant
import java.util.UUID
import org.springframework.web.bind.annotation.*

@RestController
internal class TaskQueryController(
    private val credentials: AccountCredentialsService,
    private val queries: TaskQuery,
) {
    private fun canReadBilling(request: HttpServletRequest, team: UUID? = null): Boolean {
        credentials.admin(request)
        val scopes = request.operator().permissions
        if ("finance" in scopes || "audit" in scopes) return true
        // An operations-only lookup must not reveal ownership through the team filter.
        if ("operations" !in scopes || team != null) forbidden()
        return false
    }

    @GetMapping("/admin/billing/tasks")
    @JdbcColumns
    fun tasks(request: HttpServletRequest, @RequestParam(required = false) team: UUID?,
              @RequestParam(required = false) status: String?, @RequestParam(defaultValue = "50") limit: Int,
              @RequestParam from: Instant?, @RequestParam to: Instant?): List<Map<String, Any?>> {
        val billing = canReadBilling(request, team)
        return queries.tasks(team, status, limit, HistoryWindow.require(from,to), billing)
    }

    @GetMapping("/admin/billing/tasks", params=["page"])
    fun taskPage(request: HttpServletRequest, @RequestParam team: UUID?, @RequestParam status: String?,
                 @RequestParam page: Int, @RequestParam(defaultValue="50") size: Int, @RequestParam from: Instant?, @RequestParam to: Instant?): Map<String, Any> {
        val billing = canReadBilling(request, team)
        return queries.taskPage(team, status, page, size, HistoryWindow.require(from,to), billing)
    }

    @GetMapping("/admin/billing/tasks/{requestId}/attempts")
    @JdbcColumns
    fun attempts(request: HttpServletRequest, @PathVariable requestId: UUID): List<Map<String, Any?>> {
        return queries.attempts(requestId, canReadBilling(request))
    }
}
