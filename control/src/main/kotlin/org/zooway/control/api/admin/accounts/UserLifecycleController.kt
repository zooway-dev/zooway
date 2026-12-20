package org.zooway.control.api.admin.accounts

import org.zooway.control.accounts.recovery.UserLifecycleService
import org.zooway.control.accounts.operator
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/admin/accounts/users/{userId}")
internal class UserLifecycleController(private val users: UserLifecycleService) {
    @GetMapping
    fun detail(request: HttpServletRequest, @PathVariable userId: UUID) = users.detail(request.operator(), userId)

    @GetMapping("/key-impact")
    fun keyImpact(request: HttpServletRequest, @PathVariable userId: UUID, @RequestParam(required = false) teamId: UUID?) =
        users.keyImpact(request.operator(), userId, teamId)

    @PatchMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun patch(request: HttpServletRequest, @PathVariable userId: UUID, @RequestBody input: UserLifecycleService.Profile) =
        users.patch(request.operator(), userId, input)

    @PutMapping("/status")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun status(request: HttpServletRequest, @PathVariable userId: UUID, @RequestBody input: UserLifecycleService.Status) =
        users.status(request.operator(), userId, input)
}
