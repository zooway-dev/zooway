package org.zooway.control.batch

import org.zooway.common.config.MODEL_API_PREFIX
import org.zooway.control.db.UNASSIGNED_UUID
import org.zooway.control.http.badInput
import org.zooway.control.http.missing
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import tools.jackson.databind.ObjectMapper

internal const val MEDIA_ITEM_STATUS = """CASE WHEN r.timed_out_at>TIMESTAMPTZ 'epoch' AND r.meter_status='review' THEN 'review'
    WHEN r.task_status='rejected' THEN 'failed' WHEN r.upstream_id<>'' THEN r.task_status
    WHEN i.state='review' THEN 'review' WHEN r.task_status='retry_pending' THEN 'retry_pending'
    WHEN i.state='claimed' THEN 'queued' ELSE i.state END"""

internal const val MEDIA_ITEM_RESOURCE = """LEFT JOIN async_task_resource r ON r.submission_request_id<>'$UNASSIGNED_UUID' AND r.submission_request_id=i.request_id AND r.team_id=h.team_id
    AND r.kind='media' AND r.endpoint_id=i.endpoint_id AND r.public_model=i.public_model AND r.submission_api=i.api AND NOT r.deleted"""

@Repository
internal class MediaBatchQuery(private val db: JdbcTemplate, private val mapper: ObjectMapper) {
    fun list(team: UUID, limit: Int, after: UUID?): List<Map<String, Any?>> {
        if (limit !in 1..100) badInput("Invalid media batch page size")
        val args = mutableListOf<Any>(team)
        val cursor = if (after == null) "" else {
            args += team
            args += after
            "AND (create_time,id)<(SELECT create_time,id FROM media_batch WHERE team_id=? AND id=? AND NOT deleted)"
        }
        args += limit
        return db.queryForList("""SELECT id,create_time FROM media_batch WHERE team_id=? AND NOT deleted
            $cursor ORDER BY create_time DESC,id DESC LIMIT ?""", *args.toTypedArray())
    }

    fun batch(team: UUID, batch: UUID): Map<String, Any> {
        val items = items(team, batch, null)
        if (items.isEmpty()) missing()
        val counts = items.groupingBy { it.getValue("status") as String }.eachCount()
        return mapOf("id" to batch, "counts" to counts, "items" to items)
    }

    fun item(team: UUID, batch: UUID, item: UUID): Map<String, Any?> {
        return items(team, batch, item).singleOrNull() ?: missing()
    }

    private fun items(team: UUID, batch: UUID, item: UUID?): List<Map<String, Any?>> {
        val detail = if (item == null) "" else ",i.result"
        val filter = if (item == null) "" else "AND i.request_id=?"
        val args = listOfNotNull(team, batch, item).toTypedArray()
        // The original async journal owns the status after dispatch, even if a Gateway died before reporting acceptance.
        return db.query("""SELECT i.request_id,i.custom_id,CASE WHEN r.upstream_id<>'' AND i.state='review' THEN 200 ELSE nullif(i.http_status,-1) END AS http_status,
            CASE WHEN r.upstream_id<>'' AND i.state='review' THEN NULL ELSE nullif(i.error,'') END AS error,i.api,i.public_model,i.task_path,
            CASE WHEN r.upstream_id<>'' THEN r.id END AS task_id,
            $MEDIA_ITEM_STATUS AS status
            $detail FROM media_batch h JOIN media_batch_item i ON h.id=i.batch_id AND NOT i.deleted
            $MEDIA_ITEM_RESOURCE
            WHERE h.team_id=? AND h.id=? AND NOT h.deleted $filter ORDER BY i.position""", { row, _ ->
            val map = linkedMapOf<String, Any?>("id" to row.getObject("request_id"), "custom_id" to row.getString("custom_id"),
                "status" to row.getString("status"), "api" to row.getString("api"), "model" to row.getString("public_model"))
            row.getObject("http_status")?.let { map["http_status"] = it }
            row.getString("error")?.let { map["error"] = it }
            row.getString("task_id")?.let {
                map["task_id"] = it
                map["task_url"] = MODEL_API_PREFIX + row.getString("task_path") + "/" + it
            }
            if (item != null && row.getString("status") == "succeeded") map["result"] = mapper.readTree(row.getString("result"))
            else if (item != null) row.getString("result").takeUnless { it == "{}" }?.let { map["result"] = mapper.readTree(it) }
            map
        }, *args)
    }
}
