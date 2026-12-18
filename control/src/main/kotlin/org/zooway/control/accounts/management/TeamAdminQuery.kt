package org.zooway.control.accounts.management

import org.zooway.control.accounts.auth.PORTAL_MEMBERS
import org.zooway.control.db.ControlListPage
import org.zooway.control.db.UNPAGED_ACCOUNT_LIMIT
import org.zooway.control.db.checkedAccountList
import org.zooway.control.db.listPage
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
    private val teamList = """SELECT $columns,terms.group_id AS "pricingGroup",
            w.currency,w.balance,w.reserved,w.balance-w.reserved AS available,
            (SELECT count(*) FROM $PORTAL_MEMBERS m JOIN account_user u ON u.id=m.user_id AND NOT u.deleted WHERE m.team_id=t.id AND NOT m.deleted) AS "memberCount"
            FROM account_team t LEFT JOIN $CURRENT_TEAM_TERMS terms ON terms.team_id=t.id
            LEFT JOIN billing_wallet w ON w.team_id=t.id AND NOT w.deleted WHERE NOT t.deleted ORDER BY t.name,t.id"""

    fun exists(id: UUID) = db.queryForObject("SELECT EXISTS(SELECT FROM account_team WHERE id=? AND NOT deleted)",
        Boolean::class.java, id) == true

    fun teams(): List<Map<String, Any?>> =
        db.queryForList("$teamList LIMIT ?", UNPAGED_ACCOUNT_LIMIT + 1).checkedAccountList()

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun page(page: Int, size: Int): Map<String, Any> =
        db.listPage(ControlListPage(page, size), "SELECT count(*) FROM account_team WHERE NOT deleted", teamList)

    fun team(team: UUID): Map<String, Any?> {
        val info = db.queryForList("""SELECT $columns,t.granted_models AS models
            FROM account_team t WHERE t.id=? AND NOT t.deleted""", team).singleOrNull() ?: missing()
        val members = db.queryForList("""SELECT u.id,u.login,u.status,u.display_name AS "displayName",m.team_admin AS "teamAdmin" FROM account_user u
            JOIN $PORTAL_MEMBERS m ON m.user_id=u.id WHERE m.team_id=? AND NOT m.deleted AND NOT u.deleted
            ORDER BY u.login LIMIT ?""", team, UNPAGED_ACCOUNT_LIMIT + 1)
        val detail = info.toMutableMap()
        detail["models"] = ((info["models"] as java.sql.Array).array as Array<*>).toList()
        detail["members"] = if (members.size <= UNPAGED_ACCOUNT_LIMIT) members else {
            detail["membersTruncated"] = true
            detail["membersPageUrl"] = "/admin/v1/api/accounts/teams/$team/members?page=1&size=50"
            members.take(UNPAGED_ACCOUNT_LIMIT)
        }
        return detail
    }

    fun users(): List<Map<String, Any?>> =
        db.queryForList("$userList LIMIT ?", UNPAGED_ACCOUNT_LIMIT + 1).checkedAccountList()

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun usersPage(page: Int, size: Int): Map<String, Any> {
        return db.listPage(ControlListPage(page, size), "SELECT count(*) FROM account_user WHERE NOT deleted",
            userList)
    }

    private val userList = """SELECT id,login,nullif(email,'') AS email,nullif(phone,'') AS phone,status,
        display_name AS "displayName",external_id AS "externalId",local_password_enabled AS "localPasswordEnabled"
        FROM account_user WHERE NOT deleted ORDER BY login,id"""
}
