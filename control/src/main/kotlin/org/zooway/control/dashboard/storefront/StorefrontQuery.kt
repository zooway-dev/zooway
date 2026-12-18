package org.zooway.control.dashboard.storefront

import org.zooway.control.accounts.idp.loginProvider
import org.zooway.control.accounts.idp.socialPresets
import org.zooway.control.catalog.publication.AVAILABLE_ENDPOINTS
import org.zooway.control.db.UNASSIGNED_UUID
import java.sql.Timestamp
import java.time.Instant
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

@Component
internal class StorefrontQuery(private val db: JdbcTemplate) {
    fun personalSignIns(): Int {
        val ids = db.queryForList("""SELECT id FROM external_identity_provider WHERE NOT deleted AND enabled AND portal_enabled
            AND kind='oauth2' AND preset=ANY(?) AND jit_provision AND default_team_id='$UNASSIGNED_UUID'""",
            String::class.java, socialPresets.toTypedArray())
        return ids.filterNotNull().count { db.loginProvider(it)?.allows("portal") == true }
    }

    // Only a current published protocol can count. Local blocks and ignored fields are not supplier passes.
    fun channels(since: Instant): Map<String, Any> = db.queryForObject("""
        WITH available AS (
            SELECT DISTINCT e.id,e.latest_probe AS report FROM $AVAILABLE_ENDPOINTS a
            JOIN catalog_endpoint e ON e.id=a.endpoint_id
            WHERE e.latest_probe->>'protocol'=ANY(a.protocols)
        ), passing AS (
            SELECT x.id FROM available x
            LEFT JOIN async_task_resource b ON b.id=x.report->>'taskId' AND b.endpoint_id=x.id AND b.kind='media'
                AND b.submission_request_id::text=x.report->>'requestId' AND NOT b.deleted
            WHERE (x.report->>'probedAt')::timestamptz BETWEEN ? AND now()
              AND CASE WHEN x.report->>'media'='true' THEN
                CASE WHEN x.report->>'taskId' IS NULL THEN x.report->>'state'='pass' ELSE b.task_status='succeeded' END
              ELSE jsonb_array_length(x.report->'cases')>0 AND NOT EXISTS (
                SELECT FROM jsonb_array_elements(x.report->'cases') r
                WHERE r->>'status' IS DISTINCT FROM 'pass' OR r->>'localProfile' IS NOT NULL
              ) END
        ) SELECT count(*) AS published,count(p.id) AS verified
          FROM (SELECT DISTINCT endpoint_id FROM $AVAILABLE_ENDPOINTS a) e
          LEFT JOIN passing p ON p.id=e.endpoint_id""", { row,_ ->
        mapOf("published" to row.getInt("published"), "verified" to row.getInt("verified"))
    }, Timestamp.from(since))
}
