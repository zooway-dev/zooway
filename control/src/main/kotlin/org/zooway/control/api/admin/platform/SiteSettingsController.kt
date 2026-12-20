package org.zooway.control.api.admin.platform

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.config.site.SitePresetUpdate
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
        return site.adminSite()
    }

    @PutMapping
    fun put(request: HttpServletRequest, @RequestBody update: SiteUpdate): Map<String,Any?> {
        auth.admin(request)
        return site.save(update)
    }

    @GetMapping("/preset")
    fun preset(request: HttpServletRequest): Map<String,String> {
        auth.admin(request)
        return mapOf("sitePreset" to site.sitePreset())
    }

    @PutMapping("/preset")
    fun putPreset(request: HttpServletRequest, @RequestBody update: SitePresetUpdate): Map<String,String> {
        auth.admin(request)
        return mapOf("sitePreset" to site.savePreset(update))
    }
}
