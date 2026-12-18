package org.zooway.control.accounts.portal

import org.zooway.control.accounts.auth.PORTAL_MEMBERS
import org.zooway.control.http.missing
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate

/** Use the caller's primary connection and transaction for both membership and the scoped report. */
internal fun JdbcTemplate.requirePortalMember(user: UUID, team: UUID) {
    if (queryForObject("""SELECT EXISTS(SELECT FROM $PORTAL_MEMBERS m
                JOIN account_user u ON u.id=m.user_id AND u.status='active' AND NOT u.deleted
                JOIN account_team t ON t.id=m.team_id AND NOT t.deleted
                WHERE m.team_id=? AND m.user_id=? AND NOT m.deleted)""",
                Boolean::class.java, team, user) != true) missing()
}
