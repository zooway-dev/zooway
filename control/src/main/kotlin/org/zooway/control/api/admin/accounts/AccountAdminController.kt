package org.zooway.control.api.admin.accounts

import org.zooway.control.http.response.FinancialResponse
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.accounts.management.AccountAdministrationService
import org.zooway.control.accounts.management.AccountAdministrationService.CreatedTeam
import org.zooway.control.accounts.management.AccountAdministrationService.KeyOptions
import org.zooway.control.accounts.management.AccountAdministrationService.MemberRole
import org.zooway.control.accounts.management.AccountAdministrationService.Models
import org.zooway.control.accounts.management.AccountAdministrationService.NewTeam
import org.zooway.control.accounts.management.AccountAdministrationService.NewUser
import org.zooway.control.accounts.management.AccountAdministrationService.TeamExpiry
import org.zooway.control.accounts.operator
import org.zooway.control.pricing.preview.PricingPreviewFacade
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/admin/accounts")
internal class AccountAdminController(
    private val credentials: AccountCredentialsService,
    private val directory: AccountAdministrationService,
    private val pricing: PricingPreviewFacade,
) {
    @PostMapping("/users")
    @ResponseStatus(HttpStatus.CREATED)
    fun createUser(request: HttpServletRequest, @RequestBody user: NewUser): Map<String, UUID> {
        credentials.admin(request)
        return directory.createUser(user)
    }

    @GetMapping("/users")
    fun users(request: HttpServletRequest): List<Map<String, Any?>> {
        credentials.admin(request)
        return directory.users()
    }

    @PostMapping("/teams")
    @ResponseStatus(HttpStatus.CREATED)
    fun createTeam(request: HttpServletRequest, @RequestBody team: NewTeam): CreatedTeam {
        return directory.createTeam(team, "finance" in request.operator().permissions)
    }

    @GetMapping("/users", params=["page"])
    fun usersPage(request: HttpServletRequest, @RequestParam page: Int, @RequestParam(defaultValue="50") size: Int,
                  @RequestParam(required=false) q: String? = null,
                  @RequestParam(required=false) availableForTeam: UUID? = null): Map<String, Any> {
        credentials.admin(request)
        return directory.usersPage(page, size, q, availableForTeam)
    }

    @FinancialResponse
    @GetMapping("/teams")
    fun teams(request: HttpServletRequest): List<Map<String, Any?>> {
        credentials.admin(request)
        return directory.teams()
    }

    @FinancialResponse
    @GetMapping("/teams", params=["page"])
    fun teamsPage(request: HttpServletRequest, @RequestParam page: Int, @RequestParam(defaultValue="50") size: Int,
                  @RequestParam(required=false) q: String? = null,
                  @RequestParam(defaultValue="false") excludeDiagnostic: Boolean = false,
                  @RequestParam(defaultValue="false") diagnosticOnly: Boolean = false,
                  @RequestParam(defaultValue="false") internalOnly: Boolean = false,
                  @RequestParam(defaultValue="false") commercialOnly: Boolean = false): Map<String, Any> {
        credentials.admin(request)
        return directory.teamsPage(page, size, q, excludeDiagnostic, diagnosticOnly, internalOnly, commercialOnly)
    }

    @GetMapping("/teams/{team}")
    fun team(request: HttpServletRequest, @PathVariable team: UUID): Map<String, Any?> {
        credentials.admin(request)
        return directory.team(team)
    }

    @GetMapping("/choices/teams")
    fun teamChoices(request: HttpServletRequest, @RequestParam q: String, @RequestParam page: Int,
                    @RequestParam(defaultValue = "50") size: Int): Map<String, Any> {
        credentials.admin(request)
        return directory.choices(page, size, q, null)
    }

    @GetMapping("/choices/users")
    fun userChoices(request: HttpServletRequest, @RequestParam teamId: UUID, @RequestParam q: String,
                    @RequestParam page: Int, @RequestParam(defaultValue = "50") size: Int): Map<String, Any> {
        credentials.admin(request)
        return directory.choices(page, size, q, teamId)
    }

    @PostMapping("/teams/{team}/key-options")
    fun keyOptions(request: HttpServletRequest, @PathVariable team: UUID, @RequestBody options: KeyOptions): Map<String, Any> {
        credentials.admin(request)
        return directory.keyOptions(team, options)
    }

    @PutMapping("/teams/{team}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun updateTeam(request: HttpServletRequest, @PathVariable team: UUID, @RequestBody change: TeamExpiry) {
        credentials.admin(request)
        directory.updateTeam(team, change)
    }

    @PutMapping("/teams/{team}/members/{user}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun addMember(request: HttpServletRequest, @PathVariable team: UUID, @PathVariable user: UUID,
                  @RequestBody(required = false) role: MemberRole? = null) {
        credentials.admin(request)
        directory.addMember(team, user, role)
    }

    @DeleteMapping("/teams/{team}/members/{user}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun removeMember(request: HttpServletRequest, @PathVariable team: UUID, @PathVariable user: UUID) {
        credentials.admin(request)
        directory.removeMember(team, user)
    }

    @PutMapping("/teams/{team}/models")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun models(request: HttpServletRequest, @PathVariable team: UUID, @RequestBody grant: Models) {
        credentials.admin(request)
        directory.models(team, grant) { reviewed ->
            credentials.verifyOperatorRead(request, "/admin/pricing/preview")
            pricing.verifyGrant(team, reviewed.publicModel, reviewed.api, reviewed.revision)
        }
    }
}
