package org.zooway.control.api.admin.accounts

import org.zooway.control.accounts.keys.UserKeyImpactQuery
import org.zooway.control.accounts.operator
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
internal class UserKeyImpactController(private val impact: UserKeyImpactQuery) {
    @GetMapping("/admin/accounts/users/{userId}/key-impact")
    fun inspect(request: HttpServletRequest, @PathVariable userId: UUID, @RequestParam(required=false) teamId: UUID?) =
        impact.inspect(request.operator(), userId, teamId)
}
