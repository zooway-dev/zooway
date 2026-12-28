package org.zooway.control.accounts.store

import org.zooway.control.catalog.EFFECTIVE_TEAM_MODELS
import org.zooway.control.catalog.publishedEndpointAllowed
import org.zooway.control.db.ReceiptRows
import org.zooway.control.http.ControlProblem
import org.zooway.control.http.forbidden
import org.zooway.control.http.missing
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class AccountRepo(private val db: JdbcTemplate) {
    fun create(user: UUID, email: String, hash: String) =
        db.update("""INSERT INTO account_user(id,login,email,password_hash) VALUES (?,?,?,?) ON CONFLICT DO NOTHING""",
            user, email, email, hash) == 1

    fun createExternal(id: UUID, name: String, email: String, display: String): Boolean =
        db.update("""INSERT INTO account_user(id,login,email,display_name,password_hash,local_password_enabled)
            SELECT ?,?,?,?,'',false WHERE NOT EXISTS(SELECT FROM account_user WHERE email<>'' AND email=?)
            AND NOT EXISTS(SELECT FROM account_user WHERE login=? AND ?<>'')
            AND NOT EXISTS(SELECT FROM operator_account WHERE login IN (?,?)) ON CONFLICT DO NOTHING""",id,name,email,display,name,email,email,name,email) != 0

    // After the singleton, take the owner row. Login and key issuance take only FOR SHARE on it:
    // the disable either sees their newly issued credentials or commits before they can be issued.
    fun lockStatus(id: UUID): String =
        db.queryForList("SELECT status FROM account_user WHERE id=? AND NOT deleted FOR UPDATE", String::class.java, id)
            .singleOrNull() ?: missing()

    // Confirmations only, after the source, operator state and provider. Manual grant and role
    // edits take SHARE on this same owner. Take the existing write locks in ID order before
    // reading their grants, so removing a last source cannot race a reviewed "access retained".
    fun lockDirectoryMembershipOwners(users: Set<UUID>) {
        if (users.isNotEmpty()) db.queryForList("""SELECT id FROM account_user
            WHERE id=ANY(?::uuid[]) AND NOT deleted ORDER BY id FOR UPDATE""", UUID::class.java, users.toTypedArray())
    }

    fun updateDirectoryProfile(user: UUID, email: String?, display: String?) {
        db.update("""UPDATE account_user SET email=coalesce(?,email),display_name=coalesce(?,display_name),last_update_time=clock_timestamp()
            WHERE id=? AND (email,display_name) IS DISTINCT FROM (coalesce(?,email),coalesce(?,display_name))""",email,display,user,email,display)
    }

    fun localOperatorHash(user: UUID): String? =
        db.queryForList("""SELECT password_hash FROM operator_account
            WHERE user_id=? AND local_password_enabled AND NOT deleted""", String::class.java, user).singleOrNull()

    fun reset(user: UUID, email: String, epoch: Long, hash: String): Boolean {
        val updated = db.update("""UPDATE account_user SET password_hash=?,session_epoch=session_epoch+1,last_update_time=clock_timestamp()
            WHERE id=? AND email=? AND session_epoch=? AND status='active' AND local_password_enabled AND NOT deleted""",
            hash, user, email, epoch)
        return updated == 1
    }

    fun changePortalPassword(user: UUID, digest: String, previous: String, hash: String): Boolean =
        db.update("""UPDATE account_user u SET password_hash=?,session_epoch=u.session_epoch+1,last_update_time=clock_timestamp()
            FROM account_session s WHERE s.user_id=u.id AND $PORTAL_SESSION_VALID
            AND u.id=? AND u.local_password_enabled AND u.password_hash=?""", hash, digest, user, previous) == 1

    fun contacts(user: UUID, email: String?, phone: String?, proofEpoch: Long?) {
        val updated = db.update("""UPDATE account_user SET email=coalesce(?,email),phone=coalesce(?,phone),last_update_time=clock_timestamp()
            WHERE id=? AND status='active' AND NOT deleted AND (?::bigint IS NULL OR session_epoch=?)""", email, phone, user, proofEpoch, proofEpoch)
        if (updated == 0) forbidden()
    }

    fun issueSession(digest: String, user: UUID, external: Boolean, login: String, passwordHash: String?): Int =
        db.update("""INSERT INTO account_session(digest,user_id,expires_at,session_epoch)
            SELECT ?,id,now()+interval '12 hours',session_epoch FROM account_user WHERE id=? AND status='active' AND NOT deleted
            AND (? OR (login=? AND password_hash=? AND local_password_enabled)) FOR SHARE""",
            digest, user, external, login, passwordHash)

    fun expireSessions() {
        db.update("UPDATE account_session SET last_update_time=clock_timestamp(),deleted=true WHERE NOT deleted AND expires_at<=now()")
    }

    fun revokeSession(digest: String): UUID? =
        db.queryForList("""UPDATE account_session s SET last_update_time=clock_timestamp(),deleted=true
            FROM account_user u WHERE u.id=s.user_id AND $PORTAL_SESSION_VALID RETURNING s.user_id""",
            UUID::class.java, digest).singleOrNull()

    fun initialize(id: UUID, name: String, hash: String) {
        db.update("""UPDATE account_user SET last_update_time=clock_timestamp(),login=?,password_hash=?,
            local_password_enabled=? WHERE id=?""", name, hash, hash.isNotEmpty(), id)
    }

    fun lockPortalPassword(user: UUID): PortalPassword =
        db.query("""SELECT local_password_enabled,password_hash FROM account_user
            WHERE id=? AND status='active' AND NOT deleted FOR UPDATE""",
            { row, _ -> PortalPassword(row.getBoolean(1), row.getString(2)) }, user).singleOrNull() ?: missing()

    fun setInitialPortalPassword(user: UUID, digest: String, operatorHash: String, hash: String): Boolean =
        db.update("""UPDATE account_user a SET password_hash=?,local_password_enabled=true,
            session_epoch=session_epoch+1,last_update_time=clock_timestamp()
            WHERE a.id=? AND NOT a.local_password_enabled AND a.password_hash='' AND EXISTS (
                SELECT 1 $ACTIVE_OPERATOR_SESSION AND o.user_id=a.id AND o.password_hash=? AND $PORTAL_PASSWORD_SETUP)""",
            hash, user, digest, operatorHash) == 1

    fun insertPortal(id: UUID, name: String, password: PortalPassword, displayName: String) {
        val added = db.update("""INSERT INTO account_user(id,login,password_hash,local_password_enabled,display_name)
            VALUES (?,?,?,?,?) ON CONFLICT(login) DO NOTHING""", id,name,password.hash,password.enabled,displayName)
        if (added == 0) throw ControlProblem(HttpStatus.CONFLICT, "PORTAL_USER_LINK_REQUIRED", "userId", "Portal login already exists. Link the existing userId.")
    }

    fun patchProfile(user: UUID, display: String?, externalId: String?, email: String?, phone: String?) {
        db.update("""UPDATE account_user SET display_name=coalesce(?,display_name),external_id=coalesce(?,external_id),
            email=coalesce(?,email),phone=coalesce(?,phone),last_update_time=clock_timestamp() WHERE id=?""",
            display, externalId, email, phone, user)
    }

    fun restore(user: UUID) {
        db.update("""UPDATE account_user SET status='active',disabled_reason='',disabled_at='epoch',
            last_update_time=clock_timestamp() WHERE id=?""", user)
    }

    fun disable(user: UUID, reason: String) {
        db.update("""UPDATE account_user SET status='disabled',disabled_reason=?,disabled_at=clock_timestamp(),
            last_update_time=clock_timestamp() WHERE id=?""", reason, user)
        db.update("UPDATE account_session SET deleted=true,last_update_time=clock_timestamp() WHERE user_id=? AND NOT deleted", user)
    }

    fun revokeAffinity(user: UUID) {
        db.update("""UPDATE account_affinity SET deleted=true,last_update_time=clock_timestamp()
            WHERE NOT deleted AND key_id IN (SELECT id FROM account_api_key WHERE user_id=?)""", user)
    }

    fun setVisibility(show: Boolean, user: UUID): Int =
        db.update("UPDATE account_user SET last_update_time=clock_timestamp(), show_inference_logs=? WHERE id=? AND status='active' AND NOT deleted", show, user)

    fun lockExternalProfile(user: UUID): Pair<String, String>? =
        db.query("SELECT login,status FROM account_user WHERE id=? AND NOT deleted FOR SHARE",
            { row,_ -> row.getString("login") to row.getString("status") }, user).singleOrNull()

    fun lockActiveForBinding(user: UUID): Boolean =
        db.queryForList("SELECT id FROM account_user WHERE id=? AND status='active' AND NOT deleted FOR SHARE",
            UUID::class.java, user).isNotEmpty()

    fun lockMemberOwner(team: UUID, user: UUID, adding: Boolean): Boolean {
        val active = if (adding) " AND u.status='active' AND t.id NOT IN $DIAGNOSTIC_TEAM_IDS" else ""
        return db.queryForList("""SELECT u.id FROM account_user u JOIN account_team t ON t.id=? AND NOT t.deleted
            WHERE u.id=? AND NOT u.deleted$active FOR SHARE OF u""", UUID::class.java, team, user).isNotEmpty()
    }

    fun revokeTeamAffinity(user: UUID, team: UUID) {
        db.update("""UPDATE account_affinity SET deleted=true,last_update_time=clock_timestamp() WHERE NOT deleted
            AND key_id IN (SELECT id FROM account_api_key WHERE user_id=? AND team_id=? AND NOT diagnostic)""", user, team)
    }

    fun createLocal(id: UUID, login: String, hash: String, email: String, phone: String) {
        db.update("INSERT INTO account_user(id, login, password_hash, email, phone) VALUES (?, ?, ?, ?, ?)",
            id, login, hash, email, phone)
    }

    data class ImportProfile(val login: String, val display: String, val email: String, val phone: String,
                               val active: Boolean, val deleted: Boolean, val operator: Boolean)

    fun lockImportProfile(id: UUID): ImportProfile? = db.query("""SELECT u.login,u.display_name,u.email,u.phone,u.status='active',u.deleted,
        EXISTS(SELECT FROM operator_account o WHERE o.user_id=u.id AND NOT o.deleted)
        FROM account_user u WHERE u.id=? FOR UPDATE OF u""", { r, _ ->
        ImportProfile(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getBoolean(5), r.getBoolean(6), r.getBoolean(7))
    }, id).singleOrNull()

    fun createImported(id: UUID, login: String, hash: String?, display: String, email: String, phone: String) {
        db.update("""INSERT INTO account_user(id,login,password_hash,local_password_enabled,display_name,email,phone)
            VALUES (?,?,?,?,?,?,?)""", id, login, hash.orEmpty(), hash != null, display, email, phone)
    }

    fun updateImported(id: UUID, display: String, email: String, phone: String) {
        db.update("""UPDATE account_user SET display_name=?,email=?,phone=?,last_update_time=clock_timestamp()
            WHERE id=?""", display, email, phone, id)
    }

    fun confirmAffinities(receipts: List<ConfirmedAffinity>) = db.confirmAffinities(receipts)

    fun confirmAffinity(key: UUID, model: String, api: String, endpoint: String, revision: Long, business: String,
                        deliveredAt: Instant?) =
        db.confirmAffinity(key, model, api, endpoint, revision, business, deliveredAt = deliveredAt)

    fun revokeKeyAffinity(key: UUID) {
        db.update("UPDATE account_affinity SET last_update_time=clock_timestamp(), deleted=true WHERE key_id=? AND NOT deleted", key)
    }
}

internal const val ACTIVE_KEY = """NOT k.deleted AND EXISTS (SELECT 1 FROM account_member m
    JOIN account_user u ON u.id=m.user_id JOIN account_team t ON t.id=m.team_id
    WHERE m.user_id=k.user_id AND m.team_id=k.team_id AND NOT m.deleted AND NOT u.deleted AND u.status='active' AND NOT t.deleted
    AND k.diagnostic=(m.team_id IN $DIAGNOSTIC_TEAM_IDS)
    AND ((NOT k.diagnostic AND m.portal_access) OR (k.diagnostic AND EXISTS (SELECT FROM operator_account o
        WHERE o.user_id=k.user_id AND o.enabled AND NOT o.deleted AND NOT o.must_change_password AND 'catalog'=ANY(o.permissions)))))"""

internal data class ConfirmedAffinity(val key: UUID, val model: String, val api: String, val endpoint: String,
                                     val revision: Long, val business: String, val team: UUID?, val at: Instant?)

internal fun JdbcTemplate.confirmAffinity(key: UUID, model: String, api: String, endpoint: String, revision: Long, business: String,
                                         team: UUID? = null, deliveredAt: Instant? = null) =
    confirmAffinities(listOf(ConfirmedAffinity(key,model,api,endpoint,revision,business,team,deliveredAt)))

internal fun JdbcTemplate.confirmAffinities(receipts: List<ConfirmedAffinity>) {
    if (receipts.isEmpty()) return
    val v = ReceiptRows("uuid,text,text,text,bigint,text,uuid,timestamptz",receipts.map {
        listOf(it.key,it.model,it.api,it.endpoint,it.revision,it.business,it.team,it.at)
    })
    // Check publication and current Key ownership/revision under the shared Key locks first.
    // Of the eligible receipts use the latest delivery per preference; equal times preserve the first.
    update("""WITH eligible AS MATERIALIZED (
            SELECT k.id,m.model,v.api,v.endpoint,k.revision,v.business,v.ord,
                least(coalesce(v.at,statement_timestamp()),statement_timestamp()) AS confirmed_at
            FROM account_api_key k
            JOIN ${v.sql} WITH ORDINALITY v(kid,model,api,endpoint,rev,business,team,at,ord) ON k.id=v.kid
            JOIN $EFFECTIVE_TEAM_MODELS m ON m.team_id=k.team_id AND m.model=v.model
            WHERE k.affinity_enabled AND k.revision=v.rev AND $ACTIVE_KEY AND (v.team IS NULL OR v.team=k.team_id)
            AND ${publishedEndpointAllowed("m.model","v.api","v.endpoint")} ORDER BY k.id FOR SHARE OF k)
        INSERT INTO account_affinity(key_id,model,api,endpoint,revision,business_id,confirmed_at)
        SELECT DISTINCT ON(id,model,api,business) id,model,api,endpoint,revision,business,confirmed_at FROM eligible
        ORDER BY id,model,api,business,confirmed_at DESC,ord
        ON CONFLICT(key_id,model,api,business_id) DO UPDATE SET last_update_time=clock_timestamp(),endpoint=excluded.endpoint,
            revision=excluded.revision,confirmed_at=excluded.confirmed_at,deleted=false
        WHERE account_affinity.revision<excluded.revision OR (account_affinity.revision=excluded.revision
            AND account_affinity.confirmed_at<excluded.confirmed_at)""",*v.args)
}
