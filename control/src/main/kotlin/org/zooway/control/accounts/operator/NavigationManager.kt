package org.zooway.control.accounts.operator

import org.zooway.control.accounts.store.OperatorAccountRepo
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.config.SystemConfigRepo
import java.util.UUID
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

@Component
internal class NavigationManager(private val operators: OperatorAccountRepo, private val config: SystemConfigRepo,
                                private val audit: OperatorAuditRepo) {
    @Transactional(readOnly = true)
    fun session(user: UUID, digest: String): Map<String, Any> {
        val personal = operators.navigation(user, digest, requireOperations = false)
        return mapOf("navigationPreferences" to navigationSnapshot(personal, false),
            "navigationDefaults" to navigationSnapshot(config.navigationDefaults(), true))
    }

    @Transactional(readOnly = true)
    fun read(user: UUID, digest: String, site: Boolean): Map<String, Any> {
        val personal = operators.navigation(user, digest, requireOperations = site)
        return navigationSnapshot(if (site) config.navigationDefaults() else personal, site)
    }

    @Transactional
    fun save(user: UUID, digest: String, site: Boolean, update: NavigationUpdate): Map<String, Any> {
        val current = read(user, digest, site)
        val next = update.apply(current, site)
        if (next == current) return current
        // The conditional UPDATE compares only this subtree, so concurrent unrelated settings survive.
        val saved = if (site) config.saveNavigationDefaults(update.revision, next)
            else operators.saveNavigation(user, digest, update.revision, next)
        if (!saved) update.changed()
        val summary = mapOf("revision" to next["revision"])
        if (site) audit.change("site.navigation_updated", "platform_settings", "1", summary)
        else audit.change("operator.navigation_updated", "operator", user.toString(), summary)
        return next
    }
}
