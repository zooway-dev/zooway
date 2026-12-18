package org.zooway.control.accounts.operations

import org.zooway.control.batch.MEDIA_ITEM_RESOURCE
import org.zooway.control.batch.MEDIA_ITEM_STATUS
import org.zooway.control.db.millisCeiling
import org.zooway.control.http.HistoryWindow
import java.util.UUID
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate

internal fun NamedParameterJdbcTemplate.teamTasks(
    team: UUID, kind: String, page: Int, size: Int, window: HistoryWindow,
): Map<String, Any> {
    val args = mapOf("team" to team, "kind" to kind, "size" to size, "offset" to (page - 1L) * size,
        "from" to window.fromSql, "to" to window.toSql,
        "fromMs" to window.from.millisCeiling(),"toMs" to window.to.millisCeiling())
    val tasks = """SELECT id,kind,to_timestamp(created_at_ms/1000.0) AS created_at FROM async_task_resource
        WHERE team_id=:team AND NOT deleted AND kind IN ('media','batch') AND (:kind='' OR kind=:kind) AND created_at_ms>=:fromMs AND created_at_ms<:toMs
        UNION ALL SELECT id::text,'media_batch',create_time FROM media_batch
        WHERE team_id=:team AND NOT deleted AND (:kind='' OR :kind='media_batch') AND create_time>=:from AND create_time<:to"""
    val total = queryForObject("SELECT count(*) FROM ($tasks) t", args, Long::class.java)!!
    val rows = queryForList("""WITH selected AS MATERIALIZED (SELECT * FROM ($tasks) t
        ORDER BY created_at DESC,id DESC LIMIT :size OFFSET :offset)
        SELECT t.id,t.kind,t.created_at AS "createdAt",b.submission_request_id AS "requestId",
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
        ORDER BY t.created_at DESC,t.id DESC""", args)
    return mapOf("items" to rows, "total" to total, "page" to page, "size" to size)
}
