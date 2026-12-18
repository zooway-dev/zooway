package org.zooway.control.api.admin.catalog

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.publishing.Announcement
import org.zooway.control.publishing.PublicationManagement
import org.zooway.control.publishing.PublishingPage
import org.zooway.control.publishing.Release
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
internal class PublicationController(
    private val credentials: AccountCredentialsService,
    private val publications: PublicationManagement,
) {
    @GetMapping("/admin/announcements")
    fun announcements(request: HttpServletRequest, @RequestParam(defaultValue = "1") page: Int,
                      @RequestParam(defaultValue = "50") size: Int): PublishingPage {
        credentials.admin(request)
        return publications.announcements(page, size)
    }

    @PutMapping("/admin/announcements")
    fun saveAnnouncement(request: HttpServletRequest, @RequestBody input: Announcement): Map<String, UUID> {
        credentials.admin(request)
        return publications.saveAnnouncement(input)
    }

    @DeleteMapping("/admin/announcements/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun deleteAnnouncement(request: HttpServletRequest, @PathVariable id: UUID) {
        credentials.admin(request)
        publications.deleteAnnouncement(id)
    }

    @GetMapping("/admin/changelog")
    fun adminReleases(request: HttpServletRequest, @RequestParam category: String?, @RequestParam(defaultValue = "1") page: Int,
                      @RequestParam(defaultValue = "50") size: Int): PublishingPage {
        credentials.admin(request)
        return publications.adminReleases(category, page, size)
    }

    @PutMapping("/admin/changelog")
    fun saveRelease(request: HttpServletRequest, @RequestBody input: Release): Map<String, UUID> {
        credentials.admin(request)
        return publications.saveRelease(input)
    }

    @DeleteMapping("/admin/changelog/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun deleteRelease(request: HttpServletRequest, @PathVariable id: UUID) {
        credentials.admin(request)
        publications.deleteRelease(id)
    }
}
