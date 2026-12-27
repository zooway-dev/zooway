package org.zooway.control.api.portal.account

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.accounts.operations.TeamOperationsQuery
import jakarta.servlet.http.HttpServletRequest
import org.zooway.control.http.HistoryWindow
import java.time.Instant
import java.util.UUID
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/account/teams/{team}")
internal class TeamOperationsController(
    private val auth: AccountCredentialsService,
    private val operations: TeamOperationsQuery,
) {
    @GetMapping("/concurrency")
    fun limits(request: HttpServletRequest, @PathVariable team: UUID): List<Map<String, Any?>> = operations.limits(auth.user(request), team)

    @GetMapping("/tasks")
    fun tasks(request: HttpServletRequest, @PathVariable team: UUID, @RequestParam(defaultValue = "") kind: String,
              @RequestParam(defaultValue = "1") page: Int, @RequestParam(defaultValue = "25") size: Int,
              @RequestParam from: Instant?, @RequestParam to: Instant?,
              @RequestParam(defaultValue = "team") scope: String = "team"): Map<String, Any> =
        operations.tasks(auth.user(request), team, kind, page, size, HistoryWindow.require(from,to), scope)
}
