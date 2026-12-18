package org.zooway.control.api.admin.accounts

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.config.site.PersonalModelUpdate
import org.zooway.control.config.site.SiteService
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/admin/accounts/teams/default-personal-models")
internal class PersonalModelsController(private val credentials: AccountCredentialsService, private val settings: SiteService) {
    @GetMapping
    fun defaults(request: HttpServletRequest): Map<String,Any> {
        credentials.admin(request)
        return settings.personalModels()
    }

    @PutMapping
    fun save(request: HttpServletRequest, @RequestBody input: PersonalModelUpdate): Map<String,Any> {
        credentials.admin(request)
        return settings.savePersonalModels(input)
    }
}
