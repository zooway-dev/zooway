package org.zooway.control.accounts.teams

import org.zooway.control.accounts.store.DEFAULT_TEAM_SQL
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

@Component
internal class TeamEligibilityQuery(private val db: JdbcTemplate) {
    fun externalDefaultTeamAvailable(team: UUID): Boolean =
        db.queryForList(DEFAULT_TEAM_SQL, UUID::class.java, team).isNotEmpty()

    fun nextAdminEmails(team: UUID, after: String): List<String> =
        db.query("""SELECT DISTINCT u.email FROM account_member m JOIN account_user u ON u.id=m.user_id
            WHERE m.team_id=? AND m.portal_access AND m.team_admin AND NOT m.deleted AND u.status='active'
            AND NOT u.deleted AND u.email>? ORDER BY u.email LIMIT 32""", { rs,_ -> rs.getString(1) },team,after)
}
