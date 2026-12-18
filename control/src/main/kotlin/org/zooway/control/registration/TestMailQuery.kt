package org.zooway.control.registration

import org.zooway.common.config.ADMIN_API_PREFIX
import org.zooway.control.audit.AuditAttempt
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class TestMailQuery(private val db: JdbcTemplate) {
    // OperatorAudit has already committed this request before entering the handler. Count in-flight
    // attempts too, so two replicas cannot both miss a competing send. Concurrent checks may both
    // decline; a rejected attempt does not prolong the cooldown. Signup quotas remain independent.
    fun allowed(actor: UUID, attempt: AuditAttempt, limit: Int): Boolean =
        db.queryForObject("""SELECT count(*)<=?
            AND count(*) FILTER (WHERE user_id=? AND create_time>statement_timestamp()-interval '1 minute')<=1
            AND count(*) FILTER (WHERE user_id=? AND id=? AND create_time=?)=1
            FROM operator_audit WHERE NOT deleted AND method='POST' AND route IN ('/admin/settings/test-email',?)
                AND create_time>statement_timestamp()-interval '1 hour'
                AND http_status NOT IN (400,403,429,503)""", Boolean::class.java,
            limit, actor, actor, attempt.id, attempt.created, "$ADMIN_API_PREFIX/settings/test-email") == true
}
