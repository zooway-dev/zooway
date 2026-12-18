package org.zooway.control.customerrate

import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate

// Read one job row while results are pending. Only a confirmed terminal file needs its
// unique metered lines summed; cancelled lines proven unexecuted contribute zero.
internal fun JdbcTemplate.batchTokenUsage(possibleFiles: List<UUID>): List<Pair<String, Long>> =
    query("""SELECT b.submission_request_id,CASE
        WHEN b.meter_status='collected' THEN (SELECT CASE
            WHEN b.accounting_mode='usage-only' THEN CASE WHEN count(*) FILTER(WHERE m.usage_tokens<0)>0
                THEN -1 ELSE coalesce(sum(m.usage_tokens::numeric),0) END
            WHEN count(*) FILTER (WHERE (m.delivered>=0 AND a.usage_status='consistent'
                AND a.cache_hit>=0 AND a.cache_miss>=0 AND a.output_tokens>=0) IS NOT TRUE)>0 THEN -1
            ELSE coalesce(sum(a.cache_hit::numeric+a.cache_miss+a.output_tokens),0) END
            FROM batch_meter_item m LEFT JOIN billing_attempt a ON a.request_id=m.request_id
            AND a.attempt_id=m.request_id AND NOT a.deleted WHERE m.batch_id=b.id AND NOT m.deleted)
        WHEN b.task_status='rejected' THEN 0 ELSE -1 END
        FROM async_task_resource b WHERE b.kind='batch' AND NOT b.deleted
        AND b.submission_request_id<>'00000000-0000-0000-0000-000000000000'
        AND b.submission_request_id=ANY(?::uuid[])""",
        { r,_ ->
            val total = r.getBigDecimal(2)
            val tokens = try { total.longValueExact() } catch (_: ArithmeticException) { -1L }
            r.getString(1) to tokens
        },possibleFiles.toTypedArray())
