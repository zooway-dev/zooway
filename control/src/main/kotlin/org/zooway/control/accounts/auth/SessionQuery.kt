package org.zooway.control.accounts.auth

import org.zooway.common.access.WebAudience
import org.zooway.common.access.WebSession
import org.zooway.control.accounts.store.ACTIVE_OPERATOR_SESSION
import org.zooway.control.accounts.store.PORTAL_MEMBER_ROWS
import org.zooway.control.accounts.store.PORTAL_PASSWORD_SETUP
import org.zooway.control.accounts.store.PORTAL_SESSION_VALID
import org.zooway.control.http.unauthorized
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

internal const val PORTAL_MEMBERS = "($PORTAL_MEMBER_ROWS)"

internal const val ACTIVE_PORTAL_SESSION = "FROM account_session s JOIN account_user u ON u.id=s.user_id WHERE " + PORTAL_SESSION_VALID

// Portal catalog reads check current operator permissions, independent of the portal session's age.
internal const val ACTIVE_CATALOG_OPERATOR = """SELECT 1 FROM operator_account o
    JOIN account_user account ON account.id=o.user_id
    WHERE o.enabled AND NOT o.deleted AND account.status='active' AND NOT account.deleted
        AND 'catalog'=ANY(o.permissions)"""

internal class OperatorPassword(val id: UUID, val hash: String, val mustChange: Boolean, val epoch: Long)

@Component
internal class SessionQuery(private val db: JdbcTemplate) {
    fun portalPassword(login: String): Pair<UUID, String>? =
        db.query("""SELECT id,password_hash FROM account_user
            WHERE login=? AND status='active' AND local_password_enabled AND NOT deleted""",
            { row, _ -> row.getObject(1, UUID::class.java) to row.getString(2) }, login).singleOrNull()

    fun operatorPassword(login: String): OperatorPassword? =
        db.query("""SELECT o.user_id,o.password_hash,o.must_change_password,o.session_epoch
            FROM operator_account o JOIN account_user u ON u.id=o.user_id
            WHERE o.login=? AND o.local_password_enabled AND o.enabled AND NOT o.deleted AND cardinality(o.permissions)>0
            AND u.status='active' AND NOT u.deleted""", { r, _ ->
            OperatorPassword(r.getObject(1, UUID::class.java), r.getString(2), r.getBoolean(3), r.getLong(4))
        }, login).singleOrNull()

    fun portalHash(user: UUID): String? =
        db.queryForList("SELECT password_hash FROM account_user WHERE id=? AND local_password_enabled",
            String::class.java, user).singleOrNull()

    fun portalPasswordStatus(user: UUID, digest: String): Map<String, Boolean> =
        db.query("""SELECT u.local_password_enabled AND u.password_hash<>'', $PORTAL_PASSWORD_SETUP
            $ACTIVE_OPERATOR_SESSION AND o.user_id=?""", { row, _ ->
            mapOf("portalPasswordConfigured" to row.getBoolean(1), "canSetPortalPassword" to row.getBoolean(2))
        }, digest, user).singleOrNull() ?: unauthorized()

    fun lookup(audience: WebAudience, digest: String, reason: String? = null): WebSession {
        if (audience == WebAudience.PORTAL) return db.query("SELECT s.user_id,s.expires_at " + ACTIVE_PORTAL_SESSION,
            { r, _ -> WebSession(audience, digest, r.getObject(1, UUID::class.java), r.getTimestamp(2).toInstant()) },
            digest).singleOrNull() ?: unauthorized()
        return db.query("SELECT o.user_id,o.login,o.permissions,s.expires_at,o.session_epoch " + ACTIVE_OPERATOR_SESSION,
            { r, _ -> WebSession(audience, digest, r.getObject(1, UUID::class.java), r.getTimestamp(4).toInstant(),
                r.getString(2), r.getLong(5), (r.getArray(3).array as Array<*>).filterIsInstance<String>().toSet()) },
            digest).singleOrNull() ?: unauthorized(reason)
    }
}
