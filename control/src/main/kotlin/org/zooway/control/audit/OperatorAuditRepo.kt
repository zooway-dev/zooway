package org.zooway.control.audit

import org.zooway.control.http.auditSourceIp
import org.zooway.control.http.controlRequestId
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.web.servlet.HandlerMapping
import tools.jackson.databind.json.JsonMapper

@Repository
internal class OperatorAuditRepo(private val db: JdbcTemplate) {
    fun change(action: String, targetType: String, targetId: String, summary: Map<String, Any?>) =
        db.auditChange(action, targetType, targetId, summary = summary)

    fun auditChange(action: String, targetType: String, targetId: Any, team: UUID? = null, actor: UUID? = null,
                    summary: Map<String,Any?> = emptyMap(), actorType: String = "portal_user", login: String = "",
                    sourceRequest: HttpServletRequest? = null) =
        db.auditChange(action, targetType, targetId, team, actor, summary, actorType, login, sourceRequest)

    fun beginOperatorAudit(request: HttpServletRequest, user: UUID, login: String, route: String, target: String) =
        db.beginOperatorAudit(request, user, login, route, target)

    fun finishOperatorAudit(attempt: AuditAttempt, status: Int, target: String? = null) =
        db.finishOperatorAudit(attempt, status, target)

    fun passwordChanged(id: UUID, login: String, requestId: String, route: String, sourceIp: String) {
        db.update("""INSERT INTO operator_audit(user_id,login,actor_type,request_id,method,route,target,http_status,action,target_type,target_id,source_ip)
            VALUES (?,?,'operator',?,'POST',?,?,204,'auth.password_changed','operator',?,?)""",
            id, login, requestId, route, id.toString(), id.toString(), sourceIp)
    }

    fun initialized(id: UUID, name: String, requestId: String?, route: String) {
        db.update("""INSERT INTO operator_audit(user_id,login,actor_type,request_id,method,route,target,http_status,action,target_type,target_id,source_ip)
            VALUES (?,?,'operator',?,'POST',?,?,201,'operator.initialized','operator',?,?)""",
            id, name, requestId.orEmpty(), route, id.toString(), id.toString(), currentAuditSourceIp())
    }

    fun denied(user: UUID, login: String, requestId: String, method: String, route: String, sourceIp: String) {
        db.update("""INSERT INTO operator_audit(user_id,login,actor_type,request_id,method,route,source_ip,http_status)
            VALUES (?,?,'operator',?,?,?,?,403)""", user, login, requestId, method, route, sourceIp)
    }

    fun directoryAttempt(source: String, run: UUID, requestId: String, method: String, address: String): AuditAttempt =
        db.queryForObject("""INSERT INTO operator_audit(login,actor_type,action,target_type,target_id,request_id,method,route,target,source_ip)
            VALUES (?,'sync_job','directory_sync.run','directory_sync_run',?,?,?,?,?,?) RETURNING id,create_time""",
            { row,_ -> AuditAttempt(row.getLong(1),row.getTimestamp(2)) },source,run.toString(),requestId,method,
            "directory_sync",source,address)

    fun directoryResult(attempt: AuditAttempt, run: UUID, status: String, code: Int, stats: Map<String,Any?>) {
        val summary = JsonMapper.shared().writeValueAsString(mapOf("runId" to run,"status" to status,"stats" to stats))
        db.update("""UPDATE operator_audit SET action='directory_sync.run',target_type='directory_sync_run',target_id=?,
            summary=?::jsonb,http_status=?,last_update_time=clock_timestamp() WHERE id=? AND create_time=?""",
            run.toString(),summary,code,attempt.id,attempt.created)
    }
}

internal fun JdbcTemplate.beginOperatorAudit(request: HttpServletRequest, user: UUID, login: String, route: String, target: String): AuditAttempt {
    val attempt = queryForObject("""INSERT INTO operator_audit(user_id,login,actor_type,request_id,method,route,target,source_ip)
        VALUES (?,?,'operator',?,?,?,?,?) RETURNING id,create_time""",
        { row, _ -> AuditAttempt(row.getLong(1),row.getTimestamp(2)) },
        user,login,request.controlRequestId(),request.method,route,target,auditSourceIp(request))
    request.setAttribute(AuditAttempt::class.java.name, attempt)
    return attempt
}

internal fun JdbcTemplate.finishOperatorAudit(attempt: AuditAttempt, status: Int, target: String? = null) {
    update("""UPDATE operator_audit SET last_update_time=clock_timestamp(),http_status=?,target=coalesce(?,target)
        WHERE id=? AND create_time=?""", status,target,attempt.id,attempt.created)
}

/** Called inside the business transaction. Only HTTP operations have an initiating portal or operator identity. */
internal fun JdbcTemplate.auditChange(action: String, targetType: String, targetId: Any, team: UUID? = null, actor: UUID? = null,
                                      summary: Map<String,Any?> = emptyMap(), actorType: String = "portal_user", login: String = "",
                                      sourceRequest: HttpServletRequest? = null) {
    val request = sourceRequest ?: auditRequest() ?: return
    val attempt = request.getAttribute(AuditAttempt::class.java.name) as? AuditAttempt
    if (attempt == null && actor == null) return
    val detail = JsonMapper.shared().writeValueAsString(summary)
    if (attempt != null) {
        update("""UPDATE operator_audit SET action=?,target_type=?,target_id=?,team_id=?,summary=?::jsonb,last_update_time=clock_timestamp()
            WHERE id=? AND create_time=?""", action,targetType,targetId.toString(),team ?: noAuditTeam,detail,attempt.id,attempt.created)
        return
    }
    val route = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE)?.toString().orEmpty()
    update("""INSERT INTO operator_audit(user_id,login,actor_type,action,target_type,target_id,team_id,summary,
        request_id,method,route,source_ip,http_status)
        VALUES (?,coalesce(nullif(?,''),($AUDIT_ACTOR_LOGIN),''),?,?,?,?,?,?::jsonb,?,?,?,?,200)""",
        actor,login,actor,actorType,action,targetType,targetId.toString(),team ?: noAuditTeam,detail,
        request.controlRequestId(),request.method,route,auditSourceIp(request))
}
