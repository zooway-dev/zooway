package org.zooway.control.observability.archive

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class TraceRepo(private val db: JdbcTemplate) {
    fun store(batch: List<Array<Any?>>) {
        if (batch.isNotEmpty()) db.batchUpdate("""INSERT INTO report_trace_event
            (event_day,identity_hash,occurred_at,service,event_name,request_id,attempt_id,team_id,public_model,endpoint_id,http_status,duration_ms,payload)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT (event_day,identity_hash) DO NOTHING""", batch)
    }
}
