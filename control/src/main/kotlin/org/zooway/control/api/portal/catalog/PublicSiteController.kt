package org.zooway.control.api.portal.catalog

import jakarta.servlet.http.HttpServletRequest
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.config.site.SiteService
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@RestController
internal class PublicSiteController(private val site: SiteService, private val auth: AccountCredentialsService) {
    @GetMapping("/settings/site")
    fun site(request: HttpServletRequest) = ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(site.site(auth.optionalUser(request) != null))

    @GetMapping("/settings/site/support-channels")
    fun channels(request: HttpServletRequest) = ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(site.supportChannels(auth.optionalUser(request) != null))
}
