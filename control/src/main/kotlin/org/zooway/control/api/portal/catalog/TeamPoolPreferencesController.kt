package org.zooway.control.api.portal.catalog

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.routing.pools.TeamPoolPreferences.Editable
import org.zooway.control.routing.pools.TeamPoolPreferences.Update
import org.zooway.control.routing.pools.TeamPoolPreferencesService
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/account/teams/{team}/business-pools")
internal class TeamPoolPreferencesController(
    private val auth: AccountCredentialsService,
    private val pools: TeamPoolPreferencesService,
) {
    @GetMapping
    fun list(request: HttpServletRequest, @PathVariable team: UUID): List<Editable> = pools.list(auth.user(request), team)

    @PutMapping("/{id}/members")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun save(request: HttpServletRequest, @PathVariable team: UUID, @PathVariable id: UUID, @RequestBody change: Update) = pools.save(auth.user(request), team, id, change)
}
