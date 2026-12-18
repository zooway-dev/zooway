package org.zooway.control.api.portal.catalog

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.publishing.PortalPublications
import org.zooway.control.publishing.PublishingPage
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

@RestController
internal class PortalPublicationController(
    private val credentials: AccountCredentialsService,
    private val publications: PortalPublications,
) {
    @GetMapping("/announcements/active")
    fun active(request: HttpServletRequest, @RequestParam(defaultValue = "1") page: Int,
               @RequestParam(defaultValue = "50") size: Int): ResponseEntity<PublishingPage> {
        val signedIn = credentials.optionalUser(request) != null
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).varyBy("Authorization").body(publications.active(signedIn, page, size))
    }

    @GetMapping("/catalog/changelog")
    fun published(@RequestParam category: String?, @RequestParam(defaultValue = "1") page: Int,
                  @RequestParam(defaultValue = "50") size: Int) = publications.published(category, page, size)
}
