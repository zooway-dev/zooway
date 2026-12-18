package org.zooway.control.publishing

import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

@Service
internal class PortalPublications(private val notices: PortalNoticeRepo) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun active(signedIn: Boolean, page: Int, size: Int) = notices.announcements(page, size, signedIn)

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun published(category: String?, page: Int, size: Int) = notices.releases(category, page, size, true)
}
