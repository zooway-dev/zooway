package org.zooway.control.accounts.portal

import org.zooway.control.accounts.store.AccountRepo
import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.http.forbidden
import java.util.UUID
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

@Service
internal class AccountProfileManager(
    private val accounts: AccountRepo,
    private val teams: TeamRepo,
    private val audit: OperatorAuditRepo,
) {
    @Transactional
    fun visibility(user: UUID, show: Boolean) {
        if (accounts.setVisibility(show, user) == 0) forbidden()
        audit.auditChange("user.inference_visibility_updated", "user", user, actor = user, summary = mapOf("visible" to show))
    }

    @Transactional
    fun teamConversion(user: UUID, team: UUID, enabled: Boolean) {
        val updated = teams.setTeamConversion(enabled, team, user)
        if (updated == 0) forbidden()
        audit.auditChange("team.conversion_updated", "team", team, team, user, mapOf("allowProtocolConversion" to enabled))
    }
}
