package org.zooway.control.customerrate

import org.zooway.common.media.MediaApi
import org.zooway.control.db.UNASSIGNED_UUID

private val taskApis = MediaApi.entries.filter { it.async }.joinToString(",", "(", ")") { "'${it.id}'" }

// Request IDs in the report stream can be opaque. Only convert valid hex, keeping the
// indexed submission_request_id on the task side of the lookup unchanged.
private const val reportUuid = """CASE WHEN length(replace(r.request_id,'-',''))=32
    AND translate(replace(r.request_id,'-',''),'0123456789abcdef','')=''
    THEN replace(r.request_id,'-','')::uuid END"""

/** A media admission can be in a different window from its request partition. Inline both
 * sources so each branch can use its own time index before looking up the other by ID. */
internal fun usageRateRows(reportKey: String) = """
    media_admissions AS NOT MATERIALIZED (
        SELECT submission_request_id,created_at_ms FROM async_task_resource
        WHERE kind='media' AND accounting_mode='usage-only' AND NOT deleted
            AND submission_request_id<>'$UNASSIGNED_UUID'),
    usage_inputs AS NOT MATERIALIZED (
        SELECT r.request_id,r.request_bucket,r.key_id,r.usage_tokens,r.usage_attempts,r.api IN $taskApis AS async_media
        FROM report_model_request r
        WHERE r.key_id<>'' AND NOT r.deleted $reportKey
            AND (r.usage_expected<>-1 OR r.usage_attempts<>'{}'::jsonb)),
    usage_rows AS (
        SELECT r.key_id,r.request_bucket AS bucket,r.usage_tokens,r.usage_attempts
        FROM usage_inputs r
        WHERE r.request_bucket>=:first AND r.request_bucket<:end
            AND (NOT r.async_media OR NOT EXISTS (SELECT FROM media_admissions t
                WHERE t.submission_request_id=$reportUuid AND t.submission_request_id::text=r.request_id))
        UNION ALL
        SELECT r.key_id,t.created_at_ms/10000,r.usage_tokens,r.usage_attempts
        FROM media_admissions t JOIN usage_inputs r ON r.request_id=t.submission_request_id::text
        WHERE t.created_at_ms>=:first * 10000 AND t.created_at_ms<:end * 10000 AND r.async_media)"""
