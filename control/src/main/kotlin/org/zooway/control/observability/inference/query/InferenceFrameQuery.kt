package org.zooway.control.observability.inference.query

import org.zooway.control.http.HistoryWindow
import org.zooway.control.observability.InferenceReadBudget
import org.zooway.control.observability.ObservationCursor
import org.zooway.control.observability.epochMicros
import org.zooway.control.observability.inference.model.FrameKey
import org.zooway.control.observability.inference.model.FramePart
import org.zooway.control.observability.inference.model.LEGACY_SEARCH_EVENTS
import org.zooway.control.observability.inference.model.PortalDelivery
import org.zooway.control.observability.inference.model.inferenceStorageMinute
import org.zooway.control.observability.inference.model.inferenceStorageUntil
import org.zooway.control.observability.instantFromMicros
import java.sql.Timestamp
import java.time.Instant
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

/** Read only bounded candidate anchors before loading their potentially large multipart payloads. */
@Repository
internal class InferenceFrameQuery(private val db: JdbcTemplate) {
    private fun visible(delivery: PortalDelivery?, args: MutableList<Any>): String {
        if (delivery == null) return ""
        args.add(delivery.attemptId)
        return "AND (event_name='chat_requesting' OR (attempt_id=? AND event_name NOT IN ('send_to_provider','send_to_provider_delta')))"
    }

    fun anchors(request: String, cutoff: Instant, after: ObservationCursor?, limit: Int,
                delivery: PortalDelivery?, oldId: Long? = null): List<ObservationCursor> {
        val args = mutableListOf<Any>(request, Timestamp.from(cutoff))
        val scope = visible(delivery, args)
        val position = when {
            oldId != null -> { args += oldId; "AND id=?" }
            after != null -> {
                args.addAll(listOf(Timestamp.from(instantFromMicros(after.micros)),after.index,after.identity,after.kind))
                """AND (occurred_at,event_index,attempt_id COLLATE "C",event_name COLLATE "C")>(?,?,?,?)"""
            }
            else -> ""
        }
        args += limit
        return db.query("""SELECT occurred_at,event_index,attempt_id,event_name FROM report_inference_frame
            WHERE request_id=? AND occurred_at>=? AND piece=0 AND NOT deleted $scope $position
            ORDER BY occurred_at,event_index,attempt_id COLLATE "C",event_name COLLATE "C" LIMIT ?""", { r, _ ->
            ObservationCursor(r.getTimestamp(1).toInstant().epochMicros(),r.getLong(2),r.getString(3),r.getString(4))
        }, *args.toTypedArray())
    }

    fun parts(request: String, keys: List<FrameKey>, payload: Boolean, cutoff: Instant): List<FramePart> {
        if (keys.isEmpty()) return emptyList()
        val bytes = if (payload) "p.body,p.output" else "''::bytea,''::bytea"
        return db.query("""SELECT p.attempt_id,p.event_name,p.event_index,p.piece,p.stored_bytes,p.complete,$bytes,p.elastic_id
            FROM unnest(?::text[],?::text[],?::bigint[]) k(attempt_id,event_name,event_index)
            JOIN report_inference_frame p USING(attempt_id,event_name,event_index) WHERE p.request_id=? AND NOT p.deleted
            AND (p.piece>0 OR p.occurred_at>=?)""", { r,_ ->
            FramePart(FrameKey(r.getString(1),r.getString(2),r.getLong(3)),r.getLong(4),r.getLong(5),r.getBoolean(6),
                r.getBytes(7),r.getBytes(8),r.getString(9))
        },keys.map { it.attempt }.toTypedArray(),keys.map { it.kind }.toTypedArray(),keys.map { it.index }.toLongArray(),
            request,Timestamp.from(cutoff))
    }

    fun knownAnchors(request: String, keys: List<FrameKey>, cutoff: Instant): Set<FrameKey> {
        if (keys.isEmpty()) return emptySet()
        return db.query("""SELECT p.attempt_id,p.event_name,p.event_index FROM
            unnest(?::text[],?::text[],?::bigint[]) k(attempt_id,event_name,event_index)
            JOIN report_inference_frame p USING(attempt_id,event_name,event_index)
            WHERE p.request_id=? AND p.piece=0 AND p.occurred_at>=? AND NOT p.deleted""", { r,_ ->
            FrameKey(r.getString(1),r.getString(2),r.getLong(3))
        },keys.map { it.attempt }.toTypedArray(),keys.map { it.kind }.toTypedArray(),keys.map { it.index }.toLongArray(),
            request,Timestamp.from(cutoff)).toSet()
    }

    fun partial(from: Instant, to: Instant, requests: Set<String>?): List<Pair<String, FrameKey>> {
        val args = mutableListOf<Any>(Timestamp.from(inferenceStorageMinute(from)),Timestamp.from(inferenceStorageUntil(to)),
            HistoryWindow.sqlBound(from),HistoryWindow.sqlBound(to))
        val scope = if (requests == null) "" else {
            args.add(requests.toTypedArray())
            " AND p.request_id=ANY(?::text[])"
        }
        args.add(LEGACY_SEARCH_EVENTS+1)
        return InferenceReadBudget.local { db.query("""SELECT p.request_id,p.attempt_id,p.event_name,p.event_index
            FROM report_inference_frame p WHERE NOT p.deleted AND p.storage_at>=? AND p.storage_at<?
            AND p.occurred_at>=? AND p.occurred_at<? AND p.event_name<>'send_to_provider_delta' $scope
            GROUP BY p.request_id,p.attempt_id,p.event_name,p.event_index
            HAVING bool_or(p.elastic_id<>'') OR NOT bool_or(p.complete) OR min(p.piece)<>0 OR count(*)<>max(p.piece)+1
            LIMIT ?""", { r,_ -> r.getString(1) to FrameKey(r.getString(2),r.getString(3),r.getLong(4)) },*args.toTypedArray()) }
    }
}
