package org.zooway.control.accounts.store

import org.zooway.common.i18n.uiText
import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.http.ControlProblem
import org.zooway.control.http.forbidden
import org.zooway.control.http.missing
import org.zooway.control.http.unauthorized
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

internal const val ACTIVE_OPERATOR_SESSION = """
    FROM operator_session s JOIN operator_account o ON o.user_id=s.user_id AND o.session_epoch=s.session_epoch
    JOIN account_user u ON u.id=o.user_id AND u.status='active' AND NOT u.deleted
    WHERE s.digest=? AND s.expires_at>now() AND NOT s.deleted AND NOT o.deleted
      AND o.enabled AND NOT o.must_change_password AND cardinality(o.permissions)>0"""

// A disabled local login can also mean SSO-only. Only the user created by bootstrap may opt in.
internal const val PORTAL_PASSWORD_SETUP = """NOT u.local_password_enabled AND u.password_hash=''
    AND o.local_password_enabled AND o.password_hash<>'' AND EXISTS (
        SELECT FROM operator_system_state b WHERE b.singleton AND b.initialized AND NOT b.deleted AND b.user_id=o.user_id)"""

@Repository
internal class OperatorAccountRepo(private val db: JdbcTemplate) {
    fun navigation(user: UUID, digest: String, requireOperations: Boolean): JsonNode = db.query(
        """SELECT coalesce(o.preferences->'navigation','{}'::jsonb),'operations'=ANY(o.permissions)
           $ACTIVE_OPERATOR_SESSION AND o.user_id=?""", { row, _ ->
            if (requireOperations && !row.getBoolean(2)) forbidden()
            JsonMapper.shared().readTree(row.getString(1))
        }, digest, user).singleOrNull() ?: unauthorized()

    fun saveNavigation(user: UUID, digest: String, revision: String, next: Map<String, Any>): Boolean =
        db.update("""UPDATE operator_account a SET last_update_time=clock_timestamp(),
            preferences=preferences || jsonb_build_object('navigation',?::jsonb)
            WHERE a.user_id=? AND a.enabled AND NOT a.deleted
              AND coalesce(a.preferences->'navigation'->>'revision','0')=?
              AND EXISTS (SELECT 1 $ACTIVE_OPERATOR_SESSION AND o.user_id=a.user_id AND o.session_epoch=a.session_epoch)""",
            JsonMapper.shared().writeValueAsString(next), user, revision, digest) == 1

    fun issueSession(digest: String, user: UUID, epoch: Long, external: Boolean): Int =
        db.update("""INSERT INTO operator_session(digest,user_id,expires_at,session_epoch)
            SELECT ?,o.user_id,now()+interval '12 hours',o.session_epoch
            FROM account_user u JOIN operator_account o ON o.user_id=u.id
            WHERE u.id=? AND u.status='active' AND NOT u.deleted AND o.session_epoch=? AND (? OR o.local_password_enabled)
            AND o.enabled AND NOT o.must_change_password AND NOT o.deleted AND cardinality(o.permissions)>0 FOR SHARE OF u,o""",
            digest, user, epoch, external)

    fun expireSessions() {
        db.update("UPDATE operator_session SET last_update_time=clock_timestamp(),deleted=true WHERE NOT deleted AND expires_at<=now()")
    }

    fun revokeSession(digest: String): Int =
        db.update("UPDATE operator_session SET last_update_time=clock_timestamp(), deleted=true WHERE digest=? AND NOT deleted", digest)

    fun changePassword(user: UUID, epoch: Long, previous: String, replacement: String): Pair<UUID, String>? =
        db.query("""UPDATE operator_account SET last_update_time=clock_timestamp(), password_hash=?,must_change_password=false,session_epoch=session_epoch+1
            WHERE user_id=? AND session_epoch=? AND password_hash=? AND enabled AND local_password_enabled AND NOT deleted AND cardinality(permissions)>0
            RETURNING user_id,login""", { r, _ -> r.getObject(1, UUID::class.java) to r.getString(2) },
            replacement, user, epoch, previous).singleOrNull()

    fun initialize(id: UUID, name: String, hash: String, mustChange: Boolean) {
        db.update("""UPDATE operator_account SET last_update_time=clock_timestamp(),login=?,password_hash=?,
            must_change_password=? WHERE user_id=?""", name, hash, mustChange, id)
    }

    fun insert(id: UUID, name: String, hash: String, scopes: Set<String>, local: Boolean, displayName: String) {
        val added = db.update("""INSERT INTO operator_account(user_id,login,password_hash,permissions,local_password_enabled,must_change_password,display_name)
            VALUES (?,?,?,?,?,?,?) ON CONFLICT DO NOTHING""", id,name,hash,scopes.toTypedArray(),local,local,displayName)
        if (added != 1) throw ControlProblem(HttpStatus.CONFLICT, "OPERATOR_ALREADY_EXISTS", "login", "Operator already exists.")
    }

    fun lockPermissions(userId: UUID, currentEpoch: Long? = null): Set<String> =
        db.query("SELECT permissions,session_epoch,enabled,must_change_password FROM operator_account WHERE user_id=? AND NOT deleted FOR UPDATE",
            { row,_ ->
                if (currentEpoch != null && (row.getLong(2) != currentEpoch || !row.getBoolean(3) || row.getBoolean(4))) forbidden()
                (row.getArray(1).array as Array<*>).filterIsInstance<String>().toSet()
            },userId).singleOrNull() ?: missing()

    fun permissions(userId: UUID, next: Set<String>) {
        db.update("""UPDATE operator_account SET last_update_time=clock_timestamp(), permissions=?,session_epoch=session_epoch+?
            WHERE user_id=?""",next.toTypedArray(), if (next.isEmpty()) 1 else 0, userId)
    }

    fun status(userId: UUID, enabled: Boolean) {
        val updated = db.update("""UPDATE operator_account SET last_update_time=clock_timestamp(), session_epoch=session_epoch+CASE WHEN enabled<>? THEN 1 ELSE 0 END,
            enabled=? WHERE user_id=? AND NOT deleted""", enabled, enabled, userId)
        if (updated == 0) missing()
    }

    fun disable(user: UUID) {
        db.update("""UPDATE operator_account SET enabled=false,session_epoch=session_epoch+1,last_update_time=clock_timestamp()
            WHERE user_id=? AND NOT deleted""", user)
        db.update("UPDATE operator_session SET deleted=true,last_update_time=clock_timestamp() WHERE user_id=? AND NOT deleted", user)
    }

    fun lockExternalOperator(user: UUID): OperatorIdentity = db.query("""SELECT login,permissions,session_epoch,enabled,must_change_password FROM operator_account
            WHERE user_id=? AND NOT deleted FOR SHARE""", { row,_ ->
            if (!row.getBoolean("enabled")) forbidden(uiText("auth.operatorDisabled"))
            if (row.getBoolean("must_change_password")) forbidden(uiText("auth.operatorPassword"))
            val permissions = (row.getArray("permissions").array as Array<*>).filterIsInstance<String>().toSet()
            if (permissions.isEmpty()) forbidden(uiText("auth.operatorPermissions"))
            OperatorIdentity(user,row.getString("login"),permissions,row.getLong("session_epoch"))
        },user).singleOrNull() ?: forbidden(uiText("auth.operatorInactive"))
}
