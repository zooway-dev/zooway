package org.zooway.control.accounts.store

import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

private const val ACTIVE_OWNER = """EXISTS (SELECT FROM account_user u
    WHERE u.id=account_api_key.user_id AND u.status='active' AND NOT u.deleted)"""

@Repository
internal class PortalKeyRepo(private val db: JdbcTemplate) {
    // A concurrent disable/removal either sees this committed key or wins the row lock and forces
    // this INSERT to recheck eligibility. A team has at most one wallet, which is not locked.
    fun insert(id: UUID, digest: String, name: String, prefix: String, owner: UUID, team: UUID,
               retry: Boolean, affinity: Boolean, conversion: Boolean): Boolean =
        db.update("""INSERT INTO account_api_key(id,digest,name,key_prefix,user_id,team_id,retry_enabled,affinity_enabled,allow_protocol_conversion,budget_currency)
            SELECT ?,?,?,?,m.user_id,m.team_id,?,?,?,coalesce(w.currency,'CNY')
            FROM account_member m JOIN account_team t ON t.id=m.team_id JOIN account_user u ON u.id=m.user_id
            LEFT JOIN billing_wallet w ON w.team_id=m.team_id AND NOT w.deleted
            WHERE m.user_id=? AND m.team_id=? AND m.portal_access AND NOT m.deleted AND NOT t.deleted AND NOT u.deleted AND u.status='active'
            AND m.team_id NOT IN $DIAGNOSTIC_TEAM_IDS
            FOR SHARE OF u,m""", id, digest, name, prefix, retry, affinity, conversion, owner, team) != 0

    fun insertDiagnostic(keyId: UUID, digest: String, id: UUID, team: UUID, prefix: String) {
        db.update("""INSERT INTO account_api_key(id,digest,name,user_id,team_id,diagnostic,key_prefix,allow_protocol_conversion)
            VALUES(?,?,'Operator diagnostics',?,?,true,?,false)""", keyId, digest, id, team, prefix)
    }

    fun insertPlayground(id: UUID, digest: String, user: UUID, team: UUID): Boolean =
        db.update("""INSERT INTO account_api_key(id,digest,name,user_id,team_id,playground,retry_enabled,allow_protocol_conversion)
            VALUES (?,?,'Playground',?,?,true,true,false)
            ON CONFLICT (user_id,team_id) WHERE playground AND NOT deleted DO NOTHING""",
            id, digest, user, team) == 1

    // One UPDATE preserves simultaneous edits to different fields by two callers.
    fun updateGuardrails(key: UUID, owner: UUID, neverExpires: Boolean, expiresAt: Instant?,
                         allowedModels: Set<String>?, rpm: Int?, tpm: Long?, ips: Set<String>?,
                         period: String?, limit: BigDecimal?, currency: String?): Int =
        db.update("""UPDATE account_api_key SET last_update_time=clock_timestamp(),
            expires_at=CASE WHEN ? THEN 'infinity'::timestamptz ELSE coalesce(?,expires_at) END,
            allowed_models=coalesce(?::text[],allowed_models),rpm_limit=coalesce(?,rpm_limit),tpm_limit=coalesce(?,tpm_limit),
            allowed_ips=coalesce(?::text[],allowed_ips),budget_period=coalesce(?,budget_period),
            budget_limit=coalesce(?,budget_limit),budget_currency=coalesce(?,budget_currency)
            WHERE id=? AND user_id=? AND NOT diagnostic AND NOT playground AND NOT deleted AND $ACTIVE_OWNER""",
            neverExpires, expiresAt?.let(Timestamp::from), allowedModels?.toTypedArray(), rpm, tpm,
            ips?.toTypedArray(), period, limit, currency, key, owner)

    fun conversion(user: UUID, key: UUID, enabled: Boolean): UUID? =
        db.queryForList("""UPDATE account_api_key SET last_update_time=clock_timestamp(), allow_protocol_conversion=?,
            revision=revision+CASE WHEN allow_protocol_conversion=? THEN 0 ELSE 1 END
            WHERE id=? AND user_id=? AND NOT diagnostic AND NOT playground AND NOT deleted AND $ACTIVE_OWNER RETURNING team_id""",
            UUID::class.java, enabled, enabled, key, user).singleOrNull()

    fun policy(owner: UUID, key: UUID, retry: Boolean, affinity: Boolean): UUID? =
        db.queryForList("""UPDATE account_api_key SET last_update_time=clock_timestamp(), revision = revision +
            CASE WHEN retry_enabled=? AND affinity_enabled=? THEN 0 ELSE 1 END,
            retry_enabled=?, affinity_enabled=? WHERE id=? AND user_id=? AND NOT diagnostic AND NOT playground AND NOT deleted AND $ACTIVE_OWNER RETURNING team_id""",
            UUID::class.java, retry, affinity, retry, affinity, key, owner).singleOrNull()

    fun revoke(owner: UUID, key: UUID): UUID? =
        db.queryForList("""UPDATE account_api_key SET last_update_time=clock_timestamp(), deleted=true
            WHERE id=? AND user_id=? AND NOT diagnostic AND NOT playground AND NOT deleted AND $ACTIVE_OWNER RETURNING team_id""",
            UUID::class.java, key, owner).singleOrNull()

    fun revokeUser(user: UUID): Int =
        db.update("UPDATE account_api_key SET deleted=true,last_update_time=clock_timestamp() WHERE user_id=? AND NOT deleted", user)

    fun revokeTeamKeys(user: UUID, team: UUID): Int =
        db.update("""UPDATE account_api_key SET deleted=true,last_update_time=clock_timestamp()
            WHERE user_id=? AND team_id=? AND NOT diagnostic AND NOT deleted""", user, team)

    fun lockBudget(key: UUID) =
        db.queryForList("""SELECT name,user_id,nullif(budget_limit,-1) AS budget_limit,budget_currency,budget_period FROM account_api_key
            WHERE id=? AND NOT deleted FOR NO KEY UPDATE""", key).singleOrNull()
}

internal fun JdbcTemplate.taskKeyBelongsToTeam(keyId: UUID, teamId: UUID): Boolean =
    queryForObject("SELECT EXISTS(SELECT FROM account_api_key WHERE id=? AND team_id=? AND NOT deleted)",
        Boolean::class.java, keyId, teamId) == true

internal fun JdbcTemplate.retainPartitionKeyActivity(child: String) {
    update("""UPDATE account_api_key k SET last_request_at=r.latest,last_update_time=statement_timestamp()
        FROM (${partitionKeyActivity(child)}) r
        WHERE k.id::text=r.key_id AND k.team_id::text=r.team_id AND k.user_id::text=r.user_id AND k.last_request_at<r.latest""")
}

internal fun JdbcTemplate.retainLateKeyActivity(
    keys: Array<String>, teams: Array<String>, users: Array<String>, times: Array<String>,
) {
    update("""WITH latest AS (
        SELECT key,team,member,max(at) AS at FROM unnest(?::text[],?::text[],?::text[],?::timestamptz[]) i(key,team,member,at)
        WHERE at<=statement_timestamp() GROUP BY key,team,member), locked AS (
        SELECT k.id,i.at FROM account_api_key k JOIN latest i ON k.id::text=i.key AND k.team_id::text=i.team
        AND k.user_id::text=i.member WHERE k.last_request_at<i.at ORDER BY k.id FOR UPDATE OF k)
        UPDATE account_api_key k SET last_request_at=l.at,last_update_time=statement_timestamp() FROM locked l WHERE k.id=l.id""",
        keys, teams, users, times)
}
