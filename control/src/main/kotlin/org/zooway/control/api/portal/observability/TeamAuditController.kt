package org.zooway.control.api.portal.observability

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.reporting.TeamAuditHistoryQuery
import org.zooway.control.http.HistoryWindow
import jakarta.servlet.http.HttpServletRequest
import java.time.Instant
import java.util.UUID
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
internal class TeamAuditController(private val auth: AccountCredentialsService, private val history: TeamAuditHistoryQuery) {
    @GetMapping("/account/teams/{teamId}/audit-logs")
    fun page(request: HttpServletRequest, @PathVariable teamId: UUID, @RequestParam from: Instant?, @RequestParam to: Instant?,
             @RequestParam userId: UUID?, @RequestParam action: String?, @RequestParam(defaultValue="1") page: Int,
             @RequestParam(defaultValue="50") size: Int) = history.page(auth.user(request),teamId,userId,action,
        HistoryWindow.require(from,to),page,size)
}
