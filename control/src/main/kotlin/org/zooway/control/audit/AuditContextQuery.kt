package org.zooway.control.audit

import org.zooway.control.http.auditSourceIp
import java.sql.Timestamp
import java.util.UUID
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes

internal val noAuditTeam = UUID(0, 0)

internal fun auditRequest() = (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request

internal fun currentAuditSourceIp(): String = auditRequest()?.let(::auditSourceIp).orEmpty()

/** create_time is also the physical partition key. Carry it even if the response finishes next month. */
internal data class AuditAttempt(val id: Long, val created: Timestamp)

// Resolve a missing login in the audit INSERT's own snapshot. Keep the historical identity
// even for a disabled user. The caller supplies the actor ID as the subquery parameter.
internal const val AUDIT_ACTOR_LOGIN = "SELECT login FROM account_user WHERE id=?"
