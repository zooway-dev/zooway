package org.zooway.control.api.admin.platform

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.config.site.SiteService
import org.zooway.control.config.site.SiteUpdate
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/admin/settings/site")
internal class SiteSettingsController(private val auth: AccountCredentialsService, private val site: SiteService) {
    @GetMapping
    fun get(request: HttpServletRequest): Map<String,Any?> {
        auth.admin(request)
        return site.site()
    }

    @PutMapping
    fun put(request: HttpServletRequest, @RequestBody update: SiteUpdate): Map<String,Any?> {
        auth.admin(request)
        return site.save(update)
    }
}
