package org.zooway.control.api.admin.identity

import org.zooway.control.accounts.idp.IdentityProviderService
import org.zooway.control.accounts.login.EnterpriseLoginFacade
import org.zooway.control.accounts.idp.ProviderLoginService
import org.zooway.control.accounts.management.AccountImportInput
import org.zooway.control.accounts.management.AccountImportResult
import org.zooway.control.accounts.management.OperatorImportService
import org.zooway.control.accounts.operator
import org.zooway.control.http.forbidden
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/admin/accounts")
internal class IdentityAdminController(private val providers: IdentityProviderService, private val input: AccountImportInput,
                                      private val importer: OperatorImportService, private val logins: ProviderLoginService,
                                      private val enterprise: EnterpriseLoginFacade) {
    @GetMapping("/identity-providers")
    fun list(request: HttpServletRequest, @RequestParam(defaultValue="1") page: Int,
             @RequestParam(defaultValue="50") size: Int, @RequestParam(defaultValue="") q: String = "") =
        providers.list(request.operator(), page, size, q)

    @PutMapping("/identity-providers/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun register(request: HttpServletRequest, @PathVariable id: String, @RequestBody metadata: IdentityProviderService.Metadata) =
        providers.save(request.operator(), id, metadata)

    @GetMapping("/identity-providers/{id}")
    fun detail(request: HttpServletRequest, @PathVariable id: String) = logins.describe(request.operator(),id)

    @PutMapping("/identity-providers/{id}/configuration")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun configure(request: HttpServletRequest, @PathVariable id: String, @RequestBody input: ProviderLoginService.Settings) =
        logins.configure(request.operator(),id,input)

    @PostMapping("/identity-providers/{id}/test")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun test(request: HttpServletRequest, @PathVariable id: String) = enterprise.test(request.operator(),id)

    @PostMapping("/operators/import", consumes=["application/json","text/csv"])
    fun apply(request: HttpServletRequest, @RequestParam(defaultValue="true") dryRun: Boolean): AccountImportResult {
        val actor = request.operator()
        if ("security" !in actor.permissions) forbidden()
        return importer.apply(actor,input.read(request),dryRun)
    }
}
