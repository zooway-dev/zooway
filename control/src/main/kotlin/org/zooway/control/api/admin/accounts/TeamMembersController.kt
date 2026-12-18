package org.zooway.control.api.admin.accounts

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.accounts.management.TeamMembersQuery
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
internal class TeamMembersController(private val credentials: AccountCredentialsService, private val members: TeamMembersQuery) {
    @GetMapping("/admin/accounts/teams/{teamId}/members")
    fun members(request: HttpServletRequest, @PathVariable teamId: UUID, @RequestParam(defaultValue = "1") page: Int,
                @RequestParam(defaultValue = "50") size: Int, @RequestParam(required = false) q: String?): Map<String, Any> {
        credentials.admin(request)
        return members.page(teamId, page, size, q)
    }
}
