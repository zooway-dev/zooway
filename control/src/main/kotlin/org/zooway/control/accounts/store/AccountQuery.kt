package org.zooway.control.accounts.store

import org.zooway.control.http.missing
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

/** Interactive portal membership excludes diagnostic-only access assigned to operators. */
internal const val PORTAL_MEMBER_ROWS = """SELECT user_id,team_id,team_admin,deleted FROM account_member WHERE portal_access"""

internal const val PORTAL_SESSION_VALID = """s.digest=? AND s.expires_at>now() AND NOT s.deleted AND s.session_epoch=u.session_epoch AND u.status='active' AND NOT u.deleted"""

internal data class PortalPassword(val enabled: Boolean, val hash: String)

@Component
internal class AccountQuery(private val db: JdbcTemplate) {
    fun portalPassword(user: UUID): PortalPassword =
        db.query("""SELECT local_password_enabled,password_hash FROM account_user
            WHERE id=? AND status='active' AND NOT deleted""",
            { row, _ -> PortalPassword(row.getBoolean(1), row.getString(2)) }, user).singleOrNull() ?: missing()
}

/** The partition name comes from the attached request partitions, held in SHARE mode by the caller. */
internal fun partitionKeyActivity(child: String) = """SELECT key_id,team_id,user_id,max(occurred_at) AS latest FROM $child
              WHERE finished AND key_id<>'' AND NOT deleted AND occurred_at<=statement_timestamp()
              GROUP BY key_id,team_id,user_id"""
