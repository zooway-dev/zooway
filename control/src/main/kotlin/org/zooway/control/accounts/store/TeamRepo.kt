package org.zooway.control.accounts.store

import org.zooway.common.i18n.uiText
import org.zooway.common.billing.WalletReservation
import org.zooway.common.id.UuidV7
import org.zooway.control.billing.ledgerRequest
import org.zooway.control.config.site.PERSONAL_SIGNUP_MODELS
import org.zooway.control.http.forbidden
import org.zooway.control.pricing.CURRENT_TEAM_TERMS
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository

internal const val DEFAULT_TEAM_SQL = """SELECT t.id FROM account_team t
    LEFT JOIN operator_system_state b ON b.diagnostic_team_id=t.id
    WHERE t.id=? AND NOT t.deleted AND b.singleton IS NULL"""

internal data class RateLimits(val rpmLimit: Long? = null, val tpmLimit: Long? = null)

internal data class TeamNode(val parent: UUID, val path: String, val depth: Int, val name: String, val cost: String,
                             val source: String, val department: String, val billingMode: String, val internalUse: Boolean)

// A slash terminates every ancestor, so the next C-collated character bounds the entire subtree.
internal const val DESCENDANT_RANGE = """org_path COLLATE "C" >= :orgFrom AND org_path COLLATE "C" < :orgUntil"""
internal fun descendantBounds(path: String, id: UUID) = mapOf("orgFrom" to "$path$id/", "orgUntil" to "$path${id}0")

// Call after the team INSERT/UPDATE, while that transaction still owns the affected rows.
// A fresh statement observes the preceding writer's version even if our UPDATE waited for it.
// All descendants move at one instant. An elapsed deadline alone is not an organization edit.
internal fun JdbcTemplate.recordTeamVersions(ids: Collection<UUID>) {
    if (ids.isEmpty()) return
    update("""WITH observed AS MATERIALIZED (SELECT clock_timestamp() AS at_time),
        teams AS (SELECT id,org_path,deleted,expires_at,jsonb_build_object(
            'name',name,'costCenter',cost_center,'parentTeamId',parent_team_id,'orgDepth',org_depth,
            'billingMode',billing_mode,'deleted',deleted) ||
            CASE WHEN internal_use THEN '{"internalUse":true}'::jsonb ELSE '{}'::jsonb END AS attributes
            FROM account_team WHERE id=ANY(?))
        INSERT INTO account_team_version(version_id,team_id,effective_at,org_path,snapshot)
        SELECT gateway_uuid_v7(),t.id,o.at_time,t.org_path,t.attributes || jsonb_build_object(
            'active',NOT t.deleted AND t.expires_at>o.at_time,'expiresAt',nullif(t.expires_at,'infinity'))
        FROM teams t CROSS JOIN observed o
        LEFT JOIN LATERAL (SELECT org_path,snapshot FROM account_team_version
            WHERE team_id=t.id AND NOT deleted ORDER BY effective_at DESC,version_id DESC LIMIT 1) prior ON true
        WHERE prior.org_path IS DISTINCT FROM t.org_path
           OR prior.snapshot - 'active' - 'expiresAt' IS DISTINCT FROM t.attributes
           OR (prior.snapshot->>'expiresAt')::timestamptz IS DISTINCT FROM nullif(t.expires_at,'infinity')""",
        ids.toTypedArray())
}

@Repository
internal class TeamRepo(private val db: JdbcTemplate) {
    // Only the fresh install transaction can still finalize its single, unpublished team snapshot.
    fun seedDiagnosticBilling(team: UUID) {
        val versions = db.update("""WITH payer AS (
                UPDATE account_team SET billing_mode='POSTPAID', last_update_time=clock_timestamp()
                WHERE id=? AND NOT deleted RETURNING id,billing_mode)
            UPDATE account_team_version v SET snapshot=v.snapshot || jsonb_build_object('billingMode',p.billing_mode),
                last_update_time=clock_timestamp()
            FROM payer p WHERE v.team_id=p.id AND NOT v.deleted""", team)
        check(versions == 1) { "Expected one initial diagnostic team version" }
    }

    fun poolAdminGroup(team: UUID, user: UUID, writing: Boolean): String? {
        // Serialize team preference edits with deletion or revocation of the editing member.
        val lock = if (writing) " FOR SHARE OF m" else ""
        return db.query("""SELECT terms.group_id FROM ($PORTAL_MEMBER_ROWS) m JOIN account_team t ON t.id=m.team_id
            JOIN account_user u ON u.id=m.user_id AND u.status='active' AND NOT u.deleted
            LEFT JOIN $CURRENT_TEAM_TERMS terms ON terms.team_id=t.id
            WHERE m.team_id=? AND m.user_id=? AND m.team_admin AND NOT m.deleted AND NOT t.deleted$lock""",
            { row, _ -> row.getString(1) ?: "" }, team, user).singleOrNull()
    }

    fun savePoolPreferences(team: UUID, id: UUID, members: String?) {
        if (members == null) db.update("UPDATE account_team SET last_update_time=clock_timestamp(), pool_preferences=pool_preferences-?::text WHERE id=?", id.toString(), team)
        else db.update("""UPDATE account_team SET last_update_time=clock_timestamp(), pool_preferences=jsonb_set(pool_preferences,ARRAY[?],?::jsonb) WHERE id=?""",
            id.toString(), members, team)
    }

    fun rateTeamExists(team: UUID): Boolean =
        db.queryForObject("SELECT EXISTS(SELECT FROM account_team WHERE id=? AND NOT deleted)", Boolean::class.java, team) == true

    fun rateMemberExists(team: UUID, member: UUID): Boolean =
        db.queryForObject("""SELECT EXISTS(SELECT FROM account_member m JOIN account_user u ON u.id=m.user_id
            WHERE m.team_id=? AND m.user_id=? AND NOT m.deleted AND NOT u.deleted)""", Boolean::class.java, team, member) == true

    fun rateLimits(team: UUID, member: UUID?): RateLimits {
        val read = RowMapper { r, _ -> RateLimits(r.getLong(1), r.getLong(2)) }
        return if (member == null) db.query("SELECT customer_rpm_limit,customer_tpm_limit FROM account_team WHERE id=? AND NOT deleted", read, team).single()
        else db.query("SELECT customer_rpm_limit,customer_tpm_limit FROM account_member WHERE team_id=? AND user_id=? AND NOT deleted", read, team, member).single()
    }

    fun updateRateLimits(team: UUID, member: UUID?, patch: RateLimits) {
        if (member == null) {
            db.update("""UPDATE account_team SET customer_rpm_limit=coalesce(?,customer_rpm_limit),customer_tpm_limit=coalesce(?,customer_tpm_limit),
                last_update_time=statement_timestamp() WHERE id=? AND NOT deleted""", patch.rpmLimit, patch.tpmLimit, team)
        } else {
            db.update("""UPDATE account_member SET customer_rpm_limit=coalesce(?,customer_rpm_limit),customer_tpm_limit=coalesce(?,customer_tpm_limit),
                last_update_time=statement_timestamp() WHERE team_id=? AND user_id=? AND NOT deleted""", patch.rpmLimit, patch.tpmLimit, team, member)
        }
    }

    fun createPersonal(user: UUID, nameHint: String): UUID {
        val team = UuidV7.create()
        val name = nameHint.substringBefore('@').trim().filterNot(Char::isISOControl).take(96).ifEmpty { user.toString() }
        val insert = "INSERT INTO account_team(id,name,granted_models) VALUES (?,?,$PERSONAL_SIGNUP_MODELS)"
        val created = db.update("$insert ON CONFLICT(parent_team_id,name) WHERE NOT deleted DO NOTHING", team, "Personal · $name")
        if (created == 0) db.update(insert, team, "Personal · $team")
        db.recordTeamVersions(listOf(team))
        db.update("INSERT INTO account_member(user_id,team_id,team_admin) VALUES (?,?,true)", user, team)
        db.update("INSERT INTO account_member_source(user_id,team_id,source_id) VALUES (?,?,'manual')", user, team)
        return team
    }

    fun memberEmail(user: UUID, team: UUID): String {
        return db.query("""SELECT u.email FROM account_member m JOIN account_user u ON u.id=m.user_id
            JOIN account_team t ON t.id=m.team_id WHERE m.user_id=? AND m.team_id=? AND m.portal_access
            AND NOT m.deleted AND u.status='active' AND NOT u.deleted AND NOT t.deleted FOR SHARE OF u,m,t""",
            { row, _ -> row.getString(1) }, user, team).singleOrNull()
            ?: forbidden(uiText("team.membership"))
    }

    fun requirePrepaidAdmin(user: UUID, team: UUID, locking: Boolean = false) {
        // Hold the current membership, account and team only through a configuration write or manual test claim.
        val lock = if (locking) " FOR SHARE OF u,m,t" else ""
        val mode = db.query("""SELECT t.billing_mode FROM account_member m JOIN account_user u ON u.id=m.user_id
            JOIN account_team t ON t.id=m.team_id WHERE m.team_id=? AND m.user_id=? AND m.portal_access AND m.team_admin
            AND NOT m.deleted AND NOT t.deleted AND NOT u.deleted AND u.status='active'$lock""",
            { rs,_ -> rs.getString(1) },team,user).singleOrNull() ?: forbidden(uiText("team.manager"))
        if (mode != "PREPAID") org.zooway.control.http.badInput(uiText("team.lowBalancePrepaid"))
    }

    fun lockPrepaidTeams(ids: List<UUID>): Set<UUID> {
        if (ids.isEmpty()) return emptySet()
        // Lock teams in PG's UUID order before their wallets, as the existing wallet configuration does.
        return db.query("SELECT id FROM account_team WHERE id=ANY(?) AND billing_mode='PREPAID' AND NOT deleted ORDER BY id FOR SHARE",
            { row, _ -> row.getObject(1, UUID::class.java) }, ids.toTypedArray()).toSet()
    }

    // JIT provisioning holds the eligible team through the membership write.
    fun externalDefaultTeamAvailable(team: UUID): Boolean =
        db.queryForList("$DEFAULT_TEAM_SQL FOR SHARE OF t", UUID::class.java, team).isNotEmpty()

    fun createManagedTeam(id: UUID, name: String, expiresAt: Instant?, internalUse: Boolean = false) {
        db.update("""INSERT INTO account_team(id,name,expires_at,internal_use,billing_mode)
            VALUES (?,?,coalesce(?::timestamptz,'infinity'),?,?)""",
            id, name, expiresAt?.let(Timestamp::from), internalUse, if (internalUse) "POSTPAID" else "PREPAID")
        if (internalUse) db.recordTeamVersions(listOf(id))
    }

    fun internalUse(team: UUID) = db.queryForObject(
        "SELECT EXISTS(SELECT FROM account_team WHERE id=? AND internal_use AND NOT deleted)", Boolean::class.java, team) == true

    fun setTeamExpiry(id: UUID, expiresAt: Instant?): Boolean {
        val updated = db.update("""UPDATE account_team SET expires_at=coalesce(?::timestamptz,'infinity'),last_update_time=clock_timestamp()
            WHERE id=? AND NOT deleted""", expiresAt?.let(Timestamp::from), id)
        if (updated != 1) return false
        db.recordTeamVersions(listOf(id))
        return true
    }

    // Compare the explicit grants, independent of ordering or any temporary audience restrictions.
    fun setModels(team: UUID, names: List<String>, expected: List<String>? = null, exclusions: Boolean = false): Int {
        val column = if (exclusions) "denied_models" else "granted_models"
        return db.update("""UPDATE account_team SET last_update_time=clock_timestamp(),
            $column=ARRAY(SELECT model FROM unnest(?::text[]) names(model) ORDER BY model)
            FROM (VALUES (?::text[])) AS prior(models)
            WHERE id=? AND NOT deleted AND (id IN $AUTO_DIAGNOSTIC_TEAM_IDS)=?
            AND (prior.models IS NULL OR ($column @> prior.models AND $column <@ prior.models))""",
            names.toTypedArray(), expected?.toTypedArray(), team, exclusions)
    }

    fun setTeamConversion(enabled: Boolean, team: UUID, user: UUID): Int =
        db.update("""UPDATE account_team t SET last_update_time=clock_timestamp(), allow_protocol_conversion=? WHERE id=? AND NOT deleted
            AND EXISTS (SELECT FROM account_member m JOIN account_user u ON u.id=m.user_id AND u.status='active' AND NOT u.deleted
                WHERE m.team_id=t.id AND m.user_id=? AND m.portal_access AND m.team_admin AND NOT m.deleted)""",
            enabled, team, user)

    fun createDepartment(id: UUID, next: TeamNode) {
        db.update("""INSERT INTO account_team(id,name,parent_team_id,org_path,org_depth,cost_center,external_source_id,external_dept_id,
            billing_mode,internal_use) VALUES (?,?,?,?,?,?,?,?,?,?)""", id, next.name, next.parent, next.path, next.depth,
            next.cost, next.source, next.department, next.billingMode, next.internalUse)
        if (next.internalUse) db.recordTeamVersions(listOf(id))
    }

    fun updateSubtree(id: UUID, old: TeamNode, next: TeamNode) {
        val bounds = descendantBounds(old.path, id)
        val prefix = old.path + id + "/"
        val moved = old.path != next.path
        val delta = next.depth - old.depth
        val descendants = if (moved) " OR ($DESCENDANT_RANGE)" else ""
        val changed = NamedParameterJdbcTemplate(db).query("""UPDATE account_team SET org_depth=org_depth+:delta,
            org_path=CASE WHEN id=:id THEN :path ELSE :prefix||substr(org_path,:start) END,
            parent_team_id=CASE WHEN id=:id THEN :parent ELSE parent_team_id END,
            name=CASE WHEN id=:id THEN :name ELSE name END, cost_center=CASE WHEN id=:id THEN :cost ELSE cost_center END,
            external_source_id=CASE WHEN id=:id THEN :source ELSE external_source_id END,
            external_dept_id=CASE WHEN id=:id THEN :department ELSE external_dept_id END,
            last_update_time=clock_timestamp() WHERE NOT deleted AND (id=:id$descendants) RETURNING id""",
            bounds + mapOf("id" to id, "delta" to delta, "path" to next.path, "prefix" to next.path + id + "/", "start" to prefix.length + 1,
                "parent" to next.parent, "name" to next.name, "cost" to next.cost, "source" to next.source,
                "department" to next.department)) { row, _ -> row.getObject(1, UUID::class.java) }
        db.recordTeamVersions(changed)
    }

    fun ensureDiagnosticMember(id: UUID, team: UUID) {
        db.update("""INSERT INTO account_member(user_id,team_id,portal_access) VALUES(?,?,false)
            ON CONFLICT (user_id,team_id) DO UPDATE SET last_update_time=clock_timestamp(), deleted=false,portal_access=account_member.portal_access AND NOT account_member.deleted""", id, team)
    }

    data class Member(val portal: Boolean, val deleted: Boolean, val admin: Boolean) {
        val visible get() = portal && !deleted
    }

    fun ensureMemberRow(user: UUID, team: UUID) {
        db.update("""INSERT INTO account_member(user_id,team_id,portal_access,deleted) VALUES (?,?,false,true)
            ON CONFLICT(user_id,team_id) DO NOTHING""", user, team)
    }

    fun lockMember(user: UUID, team: UUID) = db.query("""SELECT portal_access,deleted,team_admin
        FROM account_member WHERE user_id=? AND team_id=? FOR UPDATE""",
        { row, _ -> Member(row.getBoolean(1), row.getBoolean(2), row.getBoolean(3)) }, user, team).singleOrNull()

    // Active pre-source memberships were granted by a person. Never adopt a diagnostic row or
    // resurrect a removed source: the absence check includes historical, soft-deleted rows.
    fun adoptLegacy(user: UUID, team: UUID) {
        db.update("""INSERT INTO account_member_source(user_id,team_id,source_id)
            SELECT ?::uuid,?::uuid,'manual' WHERE NOT EXISTS
            (SELECT FROM account_member_source WHERE user_id=? AND team_id=?)""", user, team, user, team)
    }

    fun grantSource(user: UUID, team: UUID, source: String): Boolean =
        db.update("""INSERT INTO account_member_source(user_id,team_id,source_id) VALUES (?,?,?)
            ON CONFLICT(user_id,team_id,source_id) DO UPDATE SET deleted=false,last_update_time=clock_timestamp()
            WHERE account_member_source.deleted""", user, team, source) == 1

    fun restoreMember(user: UUID, team: UUID, admin: Boolean) {
        db.update("""UPDATE account_member SET portal_access=true,
            team_admin=?,deleted=false,last_update_time=clock_timestamp() WHERE user_id=? AND team_id=?""", admin, user, team)
    }

    enum class Withdrawal { UNCHANGED, OTHER_SOURCES, LAST_SOURCE }

    // Called with the member row locked. No other source can change between this write
    // and the decision to retire portal access.
    fun withdrawSource(user: UUID, team: UUID, source: String): Withdrawal {
        if (db.update("""UPDATE account_member_source SET deleted=true,last_update_time=clock_timestamp()
            WHERE user_id=? AND team_id=? AND source_id=? AND NOT deleted""", user, team, source) == 0) return Withdrawal.UNCHANGED
        val remains = db.queryForObject("SELECT EXISTS(SELECT FROM account_member_source WHERE user_id=? AND team_id=? AND NOT deleted)",
            Boolean::class.java, user, team)
        return if (remains == true) Withdrawal.OTHER_SOURCES else Withdrawal.LAST_SOURCE
    }

    fun endPortalMembership(user: UUID, team: UUID) {
        db.update("""UPDATE account_member SET last_update_time=clock_timestamp(),portal_access=false,team_admin=false,
            deleted=NOT EXISTS(SELECT FROM account_api_key WHERE team_id=? AND user_id=? AND diagnostic AND NOT deleted)
            WHERE user_id=? AND team_id=?""", team, user, user, team)
    }

    fun lockLeaseCurrency(input: WalletReservation.Request, team: UUID): String? = db.queryForList("""
        SELECT w.currency FROM account_team t JOIN account_api_key k ON k.team_id=t.id
        JOIN account_member m ON m.team_id=t.id AND m.user_id=k.user_id
        JOIN billing_wallet w ON w.team_id=t.id AND NOT w.deleted WHERE k.id=? AND t.id=? AND $ACTIVE_KEY
        AND NOT m.deleted AND NOT k.diagnostic AND k.expires_at>clock_timestamp() AND k.budget_limit<0
        AND t.billing_mode='PREPAID' AND t.prepaid_reserve_mode<>'strict'
        AND t.customer_tpm_limit<=0 AND m.customer_tpm_limit<=0 AND k.tpm_limit<=0
        AND (cardinality(k.allowed_models)=0 OR ?=ANY(k.allowed_models))
        FOR SHARE OF t,k,m""",String::class.java,input.keyId(),team,input.publicModel()).singleOrNull()

    fun lockCreditDecision(team: UUID) {
        db.queryForList("SELECT id FROM account_team WHERE id=? FOR NO KEY UPDATE",team)
    }

    fun lockBillingTerms(team: UUID) =
        db.queryForList("SELECT internal_use,billing_mode,credit_limit,nullif(credit_currency,'') AS credit_currency FROM account_team WHERE id=? AND NOT deleted FOR NO KEY UPDATE",team).singleOrNull()

    fun lockReceiptCurrency(team: UUID) =
        db.queryForList("SELECT internal_use,nullif(credit_currency,'') AS credit_currency FROM account_team WHERE id=? AND NOT deleted FOR NO KEY UPDATE",team).singleOrNull()

    fun applyBillingTerms(team: UUID, billingMode: String, creditLimit: BigDecimal?, creditCurrency: String?,
                          prepaidReserveMode: String?, recordVersion: Boolean): Instant {
        val changed = db.queryForObject("""UPDATE account_team SET last_update_time=clock_timestamp(), billing_mode=?,credit_limit=coalesce(?,credit_limit),
            credit_currency=coalesce(?,credit_currency),prepaid_reserve_mode=coalesce(?,prepaid_reserve_mode) WHERE id=? RETURNING last_update_time""",
            Timestamp::class.java,billingMode,creditLimit,creditCurrency,prepaidReserveMode,team)!!
        // Admin and organization/directory creation finalize the initial billing mode here.
        // A new postpaid team must never get an intermediate version with the DDL default.
        if (recordVersion) db.recordTeamVersions(listOf(team))
        return changed.toInstant()
    }

    fun lockCreditForAdjustment(requestId: String) {
        // Credit admission reads the team's net receivables while holding this same team row.
        db.queryForList("""SELECT t.id FROM account_team t JOIN billing_request r ON r.team_id=t.id
            WHERE ${ledgerRequest("r")} AND t.billing_mode='POSTPAID' AND t.credit_limit>=0 AND NOT t.deleted
            FOR NO KEY UPDATE OF t""", requestId)
    }

    fun lockInboxTeams(teams: Array<UUID>) = db.queryForList("""SELECT id FROM account_team WHERE id=ANY(?::uuid[]) AND NOT deleted
        ORDER BY id FOR SHARE""", UUID::class.java, teams)
}
