package org.zooway.control.accounts.operations

import org.zooway.control.batch.MEDIA_ITEM_RESOURCE
import org.zooway.control.batch.MEDIA_ITEM_STATUS
import org.zooway.control.db.millisCeiling
import org.zooway.control.http.HistoryWindow
import java.util.UUID
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate

internal fun NamedParameterJdbcTemplate.teamTasks(
    team: UUID, kind: String, page: Int, size: Int, window: HistoryWindow, owner: UUID?,
): Map<String, Any> {
    val args = mapOf("team" to team, "owner" to owner, "kind" to kind, "size" to size, "offset" to (page - 1L) * size,
        "from" to window.fromSql, "to" to window.toSql,
        "fromMs" to window.from.millisCeiling(),"toMs" to window.to.millisCeiling())
    // Revoking a key does not transfer its historical tasks. A media batch counts once in the
    // owner's summary and list even when its items also have individual provider tasks.
    val personal = if (owner == null) "" else """
        AND EXISTS (SELECT FROM account_api_key k WHERE k.id=b.concurrency_key_id
            AND k.team_id=b.team_id AND k.user_id=:owner AND NOT k.diagnostic)
        AND NOT EXISTS (SELECT FROM media_batch_item i JOIN media_batch h ON i.batch_id=h.id
            WHERE i.request_id=b.submission_request_id AND h.team_id=b.team_id AND NOT h.deleted AND NOT i.deleted)"""
    val batches = if (owner == null) "" else """
        AND EXISTS (SELECT FROM account_api_key k WHERE k.id=h.api_key_id
            AND k.team_id=h.team_id AND k.user_id=:owner AND NOT k.diagnostic)"""
    val tasks = """SELECT id,kind,to_timestamp(created_at_ms/1000.0) AS created_at FROM async_task_resource b
        WHERE team_id=:team AND NOT deleted AND kind IN ('media','batch') AND (:kind='' OR kind=:kind)
            AND created_at_ms>=:fromMs AND created_at_ms<:toMs $personal
        UNION ALL SELECT id::text,'media_batch',create_time FROM media_batch h
        WHERE team_id=:team AND NOT deleted AND (:kind='' OR :kind='media_batch')
            AND create_time>=:from AND create_time<:to $batches"""
    val details = """SELECT t.id,t.kind,t.created_at AS "createdAt",b.submission_request_id AS "requestId",
        coalesce(b.public_model,items.models) AS "publicModel",coalesce(b.submission_api,items.apis) AS api,
        coalesce(b.task_status,items.status) AS "taskStatus",CASE WHEN b.upstream_id<>'' THEN b.meter_status END AS "meterStatus"
        FROM selected t LEFT JOIN async_task_resource b ON t.kind=b.kind AND t.id=b.id AND b.team_id=:team AND NOT b.deleted
        LEFT JOIN LATERAL (SELECT string_agg(DISTINCT public_model,', ' ORDER BY public_model) AS models,
            string_agg(DISTINCT api,', ' ORDER BY api) AS apis,CASE WHEN count(*)=0 THEN NULL
                WHEN count(DISTINCT state)=1 THEN min(state)
                WHEN bool_or(state IN ('unknown','acceptance_unknown')) THEN 'acceptance_unknown'
                WHEN bool_or(state NOT IN ('succeeded','failed','cancelled','expired','rejected')) THEN 'running'
                WHEN bool_or(state='succeeded') THEN 'partial_failure' ELSE 'failed' END AS status
            FROM (SELECT i.public_model,i.api,$MEDIA_ITEM_STATUS AS state FROM media_batch h
                JOIN media_batch_item i ON i.batch_id=h.id AND NOT i.deleted $MEDIA_ITEM_RESOURCE
                WHERE t.kind='media_batch' AND h.id=CASE WHEN t.kind='media_batch' THEN t.id::uuid END
                AND h.team_id=:team AND NOT h.deleted) states) items ON t.kind='media_batch'
        """
    val summary = if (owner == null) null else queryForList("""WITH selected AS ($tasks)
        SELECT coalesce("taskStatus",'unknown') AS status,count(*) AS tasks FROM ($details) d
        GROUP BY 1 ORDER BY 1""", args)
    val total = summary?.sumOf { (it.getValue("tasks") as Number).toLong() }
        ?: queryForObject("SELECT count(*) FROM ($tasks) t", args, Long::class.java)!!
    val rows = queryForList("""WITH selected AS MATERIALIZED (SELECT * FROM ($tasks) t
        ORDER BY created_at DESC,id DESC LIMIT :size OFFSET :offset)
        $details ORDER BY t.created_at DESC,t.id DESC""", args)
    val result = mapOf("items" to rows, "total" to total, "page" to page, "size" to size)
    return if (summary == null) result else result + ("summary" to summary)
}
