package org.zooway.control.publishing

import org.zooway.control.http.badInput
import org.zooway.control.http.label
import java.util.UUID
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

@Service
internal class PublicationManagement(private val notices: PortalNoticeRepo) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun announcements(page: Int, size: Int) = notices.announcements(page, size)

    fun saveAnnouncement(input: Announcement): Map<String, UUID> {
        if (input.level !in setOf("info","warn","danger") || input.scope !in setOf("all","authenticated")) {
            badInput("Unknown announcement level or scope")
        }
        val title = label(input.title, 256)
        val content = bodyText(input.content, 32000)
        return mapOf("id" to notices.save(input.copy(title = title, content = content)))
    }

    fun deleteAnnouncement(id: UUID) = notices.delete(id, "announcement")

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun adminReleases(category: String?, page: Int, size: Int): PublishingPage {
        return notices.releases(category, page, size, false)
    }

    fun saveRelease(input: Release): Map<String, UUID> {
        if (input.category !in releaseCategories || input.models.size > 256 || input.highlights.size > 256) badInput("Invalid release fields")
        val release = input.copy(version = label(input.version, 128), title = label(input.title, 256),
            summary = bodyText(input.summary, 32000), models = input.models.map { label(it, 256) },
            highlights = input.highlights.map { bodyText(it, 2000) })
        return mapOf("id" to notices.save(release))
    }

    fun deleteRelease(id: UUID) = notices.delete(id, "release")
}
