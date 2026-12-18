package org.zooway.control.reporting

import org.zooway.control.db.ControlListPage
import org.zooway.control.maintenance.ReportingDatabase
import org.zooway.control.http.HistoryWindow
import org.zooway.control.http.badInput
import org.zooway.control.http.forbidden
import java.time.Instant
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import tools.jackson.databind.json.JsonMapper

internal data class AuditFilters(val userId: UUID? = null, val actorType: String? = null, val teamId: UUID? = null,
                                val action: String? = null, val targetType: String? = null, val targetId: String? = null,
                                val q: String? = null)

private const val windowClause = "NOT deleted AND create_time>=:from AND create_time<:to"
private const val teamIsSet = "team_id <> '00000000-0000-0000-0000-000000000000'"

@Service
internal class OperatorAuditHistoryQuery(private val reporting: ReportingDatabase) {
    fun rows(filters: AuditFilters, limit: Int, before: Long?, from: Instant?, to: Instant?): List<Map<String,Any?>> {
        if (limit !in 1..200 || (before != null && before < 1)) badInput("Invalid audit page")
        val keyword = filters.q?.trim()?.takeIf(String::isNotEmpty)
        if (keyword != null && keyword.length > 256) badInput("Audit keyword is too long")
        val window = if (keyword == null) HistoryWindow.require(from,to) else HistoryWindow.require(from,to,HistoryWindow.KEYWORD_DAYS)
        val where = mutableListOf(windowClause)
        val args = mutableMapOf<String,Any>("from" to window.fromSql,"to" to window.toSql,"limit" to limit)
        for ((column,value) in listOf("user_id" to filters.userId,"actor_type" to filters.actorType,"team_id" to filters.teamId,
            "action" to filters.action,"target_type" to filters.targetType,"target_id" to filters.targetId)) {
            if (value == null) continue
            where += "$column=:$column"
            args[column] = value
        }
        // PostgreSQL generic prepared plans cannot infer a partial index predicate from an unknown parameter.
        if (!filters.action.isNullOrEmpty()) where += "action <> ''"
        if (!filters.targetId.isNullOrEmpty()) where += "target_id <> ''"
        if (filters.teamId != null && filters.teamId != UUID(0,0)) where += teamIsSet
        if (before != null) {
            where += "id < :before"
            args["before"] = before
        }
        if (keyword != null) {
            where += "strpos(lower(concat_ws(' ',login,action,target_type,target_id,target,request_id)),lower(:q))>0"
            args["q"] = keyword
        }
        val query = """SELECT id,user_id AS "userId",login,actor_type AS "actorType",nullif(request_id,'') AS "requestId",
            method,route,nullif(target,'') AS target,http_status AS status,create_time AS "createdAt",
            nullif(team_id,'00000000-0000-0000-0000-000000000000') AS "teamId",action,target_type AS "targetType",
            target_id AS "targetId",source_ip AS "sourceIp",summary::text AS summary FROM operator_audit
            WHERE ${where.joinToString(" AND ")} ORDER BY id DESC LIMIT :limit"""
        return reporting.snapshot {
            reporting.named.queryForList(query,args).map { row ->
                row + ("summary" to JsonMapper.shared().readTree(row["summary"] as String))
            }
        }
    }
}

@Service
internal class TeamAuditHistoryQuery(private val primary: JdbcTemplate, private val reporting: ReportingDatabase) {
    // A team reference on an operator row alone never makes the row or its internal fields tenant-visible.
    private val guardrails = setOf("allowedIpCount","allowedModelCount","rpmLimit","tpmLimit","budgetPeriod","budgetLimit",
        "budgetCurrency","expiresAt","neverExpires")
    private val summaryFields = mapOf(
        "api_key.created" to guardrails + setOf("allowProtocolConversion","retryEnabled","affinityEnabled"),
        "api_key.guardrails_updated" to guardrails,
        "api_key.revoked" to emptySet(),
        "api_key.policy_updated" to setOf("retryEnabled","affinityEnabled"),
        "api_key.conversion_updated" to setOf("allowProtocolConversion"),
        "team.conversion_updated" to setOf("allowProtocolConversion"),
        "team.pool_preferences_updated" to setOf("memberCount"),
        "team.member_added" to setOf("teamAdmin"),
        "team.member_removed" to setOf("revokedKeys"),
        "team.member_role_updated" to setOf("teamAdmin"),
        "redemption.redeemed" to setOf("currency"))

    fun page(actor: UUID, team: UUID, user: UUID?, action: String?, window: HistoryWindow, number: Int, size: Int): Map<String,Any> {
        val page = ControlListPage(number,size)
        if (page.offset > 10_000) badInput("Audit offset exceeds 10000. Narrow the time window and start at page 1.")
        if (primary.dataSource === reporting.jdbc.dataSource) return reporting.snapshot {
            requireAdmin(actor,team)
            readPage(team,user,action,window,page)
        }
        // A replica may still see a revoked administrator. Release the primary connection before the scan,
        // then verify on the primary again so a revocation committed during a slow read also takes effect.
        requireAdmin(actor,team)
        val result = reporting.snapshot { readPage(team,user,action,window,page) }
        requireAdmin(actor,team)
        return result
    }

    private fun requireAdmin(actor: UUID, team: UUID) {
        val authorized = primary.queryForObject("""SELECT EXISTS(SELECT FROM account_member m JOIN account_user u ON u.id=m.user_id
            JOIN account_team t ON t.id=m.team_id WHERE m.user_id=? AND m.team_id=? AND m.team_admin AND m.portal_access
            AND u.status='active' AND NOT u.deleted AND NOT t.deleted AND NOT m.deleted)""",Boolean::class.java,actor,team)
        if (authorized != true) forbidden()
    }

    private fun readPage(team: UUID, user: UUID?, action: String?, window: HistoryWindow, page: ControlListPage): Map<String,Any> {
        val where = mutableListOf(windowClause,teamIsSet,"team_id=:team","action IN (:actions)","actor_type IN ('operator','portal_user')")
        val args = mutableMapOf<String,Any>("from" to window.fromSql,"to" to window.toSql,"team" to team,"actions" to summaryFields.keys,
            "size" to page.size,"offset" to page.offset)
        if (user != null) {
            where += "actor_type='portal_user' AND user_id=:user"
            args["user"] = user
        }
        if (action != null) {
            where += "action=:action"
            args["action"] = action
        }
        val filter = where.joinToString(" AND ")
        val sql = reporting.named
        val total = sql.queryForObject("SELECT count(*) FROM operator_audit WHERE $filter",args,Long::class.java)!!
        if (page.offset >= total) return page.result(emptyList<Any>(),total)
        val rows = sql.queryForList("""SELECT id,team_id AS "teamId",actor_type AS "actorType",
            CASE WHEN actor_type='portal_user' THEN user_id END AS "userId",action,target_type AS "targetType",target_id AS "targetId",
            create_time AS "createdAt",http_status AS status,summary::text AS summary FROM operator_audit
            WHERE $filter ORDER BY id DESC LIMIT :size OFFSET :offset""",args)
        return page.result(rows.map { row ->
            val safe = JsonMapper.shared().readTree(row["summary"] as String)
            val fields = summaryFields.getValue(row.getValue("action") as String)
            row + ("summary" to fields.filter(safe::has).associateWith { safe.get(it) })
        },total)
    }
}
