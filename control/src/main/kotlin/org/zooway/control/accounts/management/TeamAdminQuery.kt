package org.zooway.control.accounts.management

import org.zooway.control.accounts.auth.PORTAL_MEMBERS
import org.zooway.control.catalog.EFFECTIVE_TEAM_MODELS
import org.zooway.control.db.ControlListPage
import org.zooway.control.db.UNPAGED_ACCOUNT_LIMIT
import org.zooway.control.db.checkedAccountList
import org.zooway.control.db.listPage
import org.zooway.control.http.label
import org.zooway.control.http.missing
import org.zooway.control.pricing.CURRENT_TEAM_TERMS
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

@Component
internal class TeamAdminQuery(private val db: JdbcTemplate) {
    private val columns = """t.id,t.name,t.billing_mode AS "billingMode",
        nullif(t.parent_team_id,'00000000-0000-0000-0000-000000000000') AS "parentTeamId",
        t.org_path AS "orgPath",t.org_depth AS "orgDepth",t.cost_center AS "costCenter",
        t.external_source_id AS "externalSourceId",t.external_dept_id AS "externalDeptId",
        nullif(t.expires_at,'infinity') AS "expiresAt",t.expires_at<=statement_timestamp() AS expired,
        EXISTS(SELECT FROM operator_system_state WHERE singleton AND diagnostic_team_id=t.id) AS diagnostic"""
    private fun teamRows(filter: String = "") = """SELECT $columns,terms.group_id AS "pricingGroup",
            w.currency,w.balance,w.reserved,w.balance-w.reserved AS available,
            (SELECT count(*) FROM $PORTAL_MEMBERS m JOIN account_user u ON u.id=m.user_id AND NOT u.deleted WHERE m.team_id=t.id AND NOT m.deleted) AS "memberCount"
            FROM account_team t LEFT JOIN $CURRENT_TEAM_TERMS terms ON terms.team_id=t.id
            LEFT JOIN billing_wallet w ON w.team_id=t.id AND NOT w.deleted WHERE NOT t.deleted$filter ORDER BY t.name,t.id"""

    private fun keyword(q: String?) = q?.takeUnless(String::isBlank)?.let { label(it, 254) }

    fun exists(id: UUID) = db.queryForObject("SELECT EXISTS(SELECT FROM account_team WHERE id=? AND NOT deleted)",
        Boolean::class.java, id) == true

    fun teams(): List<Map<String, Any?>> =
        db.queryForList("${teamRows()} LIMIT ?", UNPAGED_ACCOUNT_LIMIT + 1).checkedAccountList()

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun page(page: Int, size: Int, q: String?): Map<String, Any> {
        val term = keyword(q)
        val filter = if (term == null) "" else " AND (t.id::text=lower(?) OR strpos(lower(t.name),lower(?))>0)"
        val args = if (term == null) emptyList() else listOf(term, term)
        return db.listPage(ControlListPage(page, size), "SELECT count(*) FROM account_team t WHERE NOT t.deleted$filter",
            teamRows(filter), args)
    }

    fun team(team: UUID): Map<String, Any?> {
        val info = db.queryForList("""SELECT $columns,t.granted_models AS models,
            ARRAY(SELECT m.model FROM $EFFECTIVE_TEAM_MODELS m WHERE m.team_id=t.id ORDER BY m.model) AS "effectiveModels"
            FROM account_team t WHERE t.id=? AND NOT t.deleted""", team).singleOrNull() ?: missing()
        val members = db.queryForList("""SELECT u.id,u.login,u.status,u.display_name AS "displayName",m.team_admin AS "teamAdmin" FROM account_user u
            JOIN $PORTAL_MEMBERS m ON m.user_id=u.id WHERE m.team_id=? AND NOT m.deleted AND NOT u.deleted
            ORDER BY u.login LIMIT ?""", team, UNPAGED_ACCOUNT_LIMIT + 1)
        val detail = info.toMutableMap()
        for (field in listOf("models", "effectiveModels")) {
            detail[field] = ((info[field] as java.sql.Array).array as Array<*>).toList()
        }
        detail["members"] = if (members.size <= UNPAGED_ACCOUNT_LIMIT) members else {
            detail["membersTruncated"] = true
            detail["membersPageUrl"] = "/admin/v1/api/accounts/teams/$team/members?page=1&size=50"
            members.take(UNPAGED_ACCOUNT_LIMIT)
        }
        return detail
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun keyOptions(team: UUID, page: Int, size: Int, q: String?): Map<String, Any> {
        val term = keyword(q)
        val filter = if (term == null) "" else """ AND (k.id::text=lower(?) OR strpos(lower(k.name),lower(?))>0
            OR strpos(lower(k.key_prefix),lower(?))>0)"""
        val from = """FROM account_api_key k JOIN $PORTAL_MEMBERS m USING(team_id,user_id)
            JOIN account_team t ON t.id=k.team_id JOIN account_user u ON u.id=k.user_id
            WHERE k.team_id=? AND NOT k.deleted AND NOT k.diagnostic AND NOT k.playground
              AND k.expires_at>now() AND t.expires_at>now() AND NOT m.deleted AND NOT t.deleted
              AND NOT u.deleted AND u.status='active'$filter"""
        val args = if (term == null) listOf(team) else listOf(team, term, term, term)
        return db.listPage(ControlListPage(page, size), "SELECT count(*) $from",
            "SELECT k.id,k.name,k.key_prefix AS prefix $from ORDER BY k.name,k.id", args)
    }

    fun users(): List<Map<String, Any?>> =
        db.queryForList("${userRows()} LIMIT ?", UNPAGED_ACCOUNT_LIMIT + 1).checkedAccountList()

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun usersPage(page: Int, size: Int, q: String?, availableForTeam: UUID? = null): Map<String, Any> {
        val term = keyword(q)
        val search = if (term == null) "" else """ AND (id::text=lower(?) OR strpos(lower(login),lower(?))>0
            OR strpos(lower(display_name),lower(?))>0)"""
        val candidates = if (availableForTeam == null) "" else """ AND status='active'
            AND EXISTS (SELECT 1 FROM account_team t WHERE t.id=? AND NOT t.deleted)
            AND NOT EXISTS (SELECT 1 FROM $PORTAL_MEMBERS m
                WHERE m.team_id=? AND m.user_id=account_user.id AND NOT m.deleted)"""
        val filter = search + candidates
        val args = listOfNotNull(term, term, term, availableForTeam, availableForTeam)
        return db.listPage(ControlListPage(page, size), "SELECT count(*) FROM account_user WHERE NOT deleted$filter",
            userRows(filter), args)
    }

    private fun userRows(filter: String = "") = """SELECT id,login,nullif(email,'') AS email,nullif(phone,'') AS phone,status,
        display_name AS "displayName",external_id AS "externalId",local_password_enabled AS "localPasswordEnabled"
        FROM account_user WHERE NOT deleted$filter ORDER BY login,id"""
}
