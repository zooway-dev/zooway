package org.zooway.control.api.portal.catalog

import org.zooway.control.config.site.SiteService
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@RestController
internal class PublicSiteController(private val site: SiteService) {
    @GetMapping("/settings/site")
    fun site() = site.site()
}
