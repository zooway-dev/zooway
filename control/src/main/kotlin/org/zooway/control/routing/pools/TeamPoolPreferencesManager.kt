package org.zooway.control.routing.pools

import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.catalog.catalogJson
import org.zooway.control.http.badInput
import org.zooway.control.http.forbidden
import org.zooway.control.http.missing
import org.zooway.control.routing.pools.TeamPoolPreferences.Editable
import org.zooway.control.routing.pools.TeamPoolPreferences.Update
import java.util.UUID
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

@Service
internal class TeamPoolPreferencesManager(
    private val teams: TeamRepo,
    private val audit: OperatorAuditRepo,
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun list(user: UUID, team: UUID, visible: (String) -> List<Editable>): List<Editable> =
        visible(teams.poolAdminGroup(team, user, writing = false) ?: forbidden())

    @Transactional
    fun save(user: UUID, team: UUID, id: UUID, change: Update, visible: (String) -> List<Editable>) {
        // Hold this member through authorization, the preferences update and the audit write.
        val group = teams.poolAdminGroup(team, user, writing = true) ?: forbidden()
        val pool = visible(group).firstOrNull { it.id == id } ?: missing()
        if (!pool.members.keys.containsAll(change.members.keys) || change.members.size > 512 ||
            change.members.values.any { it.priority() !in 0..1000 || it.weight() !in 0.001..1000.0 })
            badInput("Expected authorized pool members and valid priority/weight")
        val members = if (change.members.isEmpty()) null else catalogJson.writeValueAsString(change.members)
        teams.savePoolPreferences(team, id, members)
        audit.auditChange("team.pool_preferences_updated", "business_pool", id, team, user, mapOf("memberCount" to change.members.size))
    }
}
