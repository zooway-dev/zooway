package org.zooway.control.accounts.store

import org.zooway.control.http.missing
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

/** A stray portal flag must never turn the operator payer into a customer team. */
internal const val DIAGNOSTIC_TEAM_IDS = "(SELECT diagnostic_team_id FROM operator_system_state WHERE singleton)"
internal const val PERSONAL_TEAM = "EXISTS (SELECT FROM referral_profile owner WHERE owner.personal_team_id=t.id AND NOT owner.deleted)"
internal const val CONTRACT_TEAM = "NOT t.internal_use AND t.id NOT IN $DIAGNOSTIC_TEAM_IDS AND NOT $PERSONAL_TEAM"
internal const val AUTO_DIAGNOSTIC_TEAM_IDS =
    "(SELECT diagnostic_team_id FROM operator_system_state WHERE singleton AND diagnostic_auto_grant AND NOT deleted)"
internal const val PORTAL_MEMBER_ROWS = """SELECT user_id,team_id,team_admin,deleted FROM account_member
    WHERE portal_access AND team_id NOT IN $DIAGNOSTIC_TEAM_IDS"""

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
