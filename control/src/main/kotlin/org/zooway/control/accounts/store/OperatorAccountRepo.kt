package org.zooway.control.accounts.store

import org.zooway.common.i18n.uiText
import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.http.ControlProblem
import org.zooway.control.http.forbidden
import org.zooway.control.http.missing
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class OperatorAccountRepo(private val db: JdbcTemplate) {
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

    fun initialize(id: UUID, name: String, hash: String) {
        db.update("UPDATE operator_account SET last_update_time=clock_timestamp(), login=?,password_hash=? WHERE user_id=?", name, hash, id)
    }

    fun insert(id: UUID, name: String, hash: String, scopes: Set<String>, local: Boolean, displayName: String) {
        val added = db.update("""INSERT INTO operator_account(user_id,login,password_hash,permissions,local_password_enabled,must_change_password,display_name)
            VALUES (?,?,?,?,?,?,?) ON CONFLICT DO NOTHING""", id,name,hash,scopes.toTypedArray(),local,local,displayName)
        if (added != 1) throw ControlProblem(HttpStatus.CONFLICT, "OPERATOR_ALREADY_EXISTS", "login", "Operator already exists.")
    }

    fun lockPermissions(userId: UUID): Set<String> =
        db.query("SELECT permissions FROM operator_account WHERE user_id=? AND NOT deleted FOR UPDATE",
            { row,_ -> (row.getArray(1).array as Array<*>).filterIsInstance<String>().toSet() },userId).singleOrNull() ?: missing()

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
