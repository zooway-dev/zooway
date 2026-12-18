package org.zooway.control.accounts.management

import org.zooway.control.accounts.auth.PORTAL_MEMBERS
import org.zooway.control.db.ControlListPage
import org.zooway.control.db.listPage
import org.zooway.control.http.badInput
import org.zooway.control.http.label
import org.zooway.control.http.missing
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

@Component
internal class TeamMembersQuery(private val db: JdbcTemplate) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun page(team: UUID, number: Int, size: Int, q: String?): Map<String, Any> {
        val page = ControlListPage(number, size)
        if (page.offset > 10_000) badInput("Member offset exceeds 10000. Narrow the search and start at page 1.")
        val keyword = q?.trim()?.takeIf(String::isNotEmpty)?.let { label(it, 254) }
        if (db.queryForObject("SELECT EXISTS(SELECT FROM account_team WHERE id=? AND NOT deleted)", Boolean::class.java, team) != true) missing()
        val from = """FROM $PORTAL_MEMBERS m JOIN account_user u ON u.id=m.user_id
            WHERE m.team_id=? AND NOT m.deleted AND NOT u.deleted"""
        val filter = if (keyword == null) "" else """ AND (u.id::text=lower(?) OR strpos(lower(u.login),lower(?))>0
            OR strpos(lower(u.display_name),lower(?))>0)"""
        val args = if (keyword == null) listOf(team) else listOf(team, keyword, keyword, keyword)
        val fields = """u.id,u.login,u.status,u.display_name AS "displayName",m.team_admin AS "teamAdmin" """
        return db.listPage(page, "SELECT count(*) $from$filter", "SELECT $fields $from$filter ORDER BY u.login,u.id", args)
    }
}
