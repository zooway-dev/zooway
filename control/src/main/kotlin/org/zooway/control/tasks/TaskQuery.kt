package org.zooway.control.tasks

import org.zooway.control.db.ControlListPage
import org.zooway.control.db.UNASSIGNED_UUID
import org.zooway.control.db.listPage
import org.zooway.control.http.badInput
import org.zooway.control.http.HistoryWindow
import org.zooway.control.db.millisCeiling
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

@Service
internal class TaskQuery(private val db: JdbcTemplate) {
    fun tasks(team: UUID?, status: String?, limit: Int, window: HistoryWindow): List<Map<String, Any?>> {
        if (limit !in 1..200) badInput("Invalid task page size")
        val (filter,args) = taskFilter(team,status,window)
        return db.queryForList("$taskColumns $taskFrom WHERE $filter $taskOrder LIMIT ?", *(args + limit).toTypedArray())
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun taskPage(team: UUID?, status: String?, page: Int, size: Int, window: HistoryWindow): Map<String, Any> {
        val (filter,args) = taskFilter(team,status,window)
        return db.listPage(ControlListPage(page,size), "SELECT count(*) FROM async_task_resource b WHERE $filter",
            "$taskColumns $taskFrom WHERE $filter $taskOrder",args)
    }

    private fun taskFilter(team: UUID?, status: String?, window: HistoryWindow): Pair<String,List<Any>> {
        val filter = StringBuilder("b.kind IN ('media','batch') AND NOT b.deleted AND b.created_at_ms>=? AND b.created_at_ms<?")
        val args = mutableListOf<Any>(window.from.millisCeiling(),window.to.millisCeiling())
        if (team != null) {
            filter.append(" AND team_id=?")
            args.add(team)
        }
        if (status != null) {
            filter.append(" AND ($visibleStatus)=?")
            args.add(status)
        }
        return filter.toString() to args
    }

    private val visibleStatus = """CASE WHEN b.kind='media' AND b.timed_out_at>TIMESTAMPTZ 'epoch'
        AND b.meter_status='review' THEN 'review' ELSE b.task_status END"""
    private val taskColumns = """SELECT b.id,b.team_id,b.kind,b.endpoint_id,b.public_model,b.submission_request_id,b.created_at_ms,
            b.submission_attempt_id,b.submission_retries,b.next_recovery_at,coalesce(a.provider_status,-1) AS provider_status,nullif(a.provider_message,'') AS provider_message,
            b.concurrency_released_at,b.concurrency_release_reason,b.conflicting_provider_task_id,
            $visibleStatus AS task_status,b.task_status AS observed_task_status,b.status_observed_at,b.poll_deadline AS execution_deadline,
            b.timed_out_at,CASE WHEN b.upstream_id<>'' OR b.timed_out_at<>TIMESTAMPTZ 'epoch' THEN b.meter_status END AS meter_status"""

    private val taskFrom = """FROM async_task_resource b LEFT JOIN async_task_attempt a ON a.request_id=b.submission_request_id
            AND a.attempt_id=b.submission_attempt_id AND NOT a.deleted"""

    private val taskOrder = "ORDER BY b.created_at_ms DESC,b.id"

    fun attempts(requestId: UUID): List<Map<String, Any?>> {
        return db.queryForList("""SELECT request_id,attempt_id,retry_number,started_at,outcome,observed_at,provider_status,nullif(provider_message,'') AS provider_message,provider_task_id
            FROM async_task_attempt a WHERE request_id=? AND NOT a.deleted AND EXISTS
            (SELECT FROM async_task_resource b WHERE b.submission_request_id<>'$UNASSIGNED_UUID' AND b.submission_request_id=a.request_id AND NOT b.deleted) ORDER BY retry_number""", requestId)
    }
}
