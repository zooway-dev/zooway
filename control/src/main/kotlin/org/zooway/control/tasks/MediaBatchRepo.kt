package org.zooway.control.tasks

import org.zooway.common.billing.BillingMode
import org.zooway.common.billing.WalletReservation
import org.zooway.common.id.UuidV7
import org.zooway.common.media.MediaBatch
import org.zooway.control.alerts.queueMediaTimeouts
import org.zooway.control.billing.ledger.reviewTimedOutMedia
import org.zooway.control.billing.wallet.releaseUnsentMediaHolds
import org.zooway.control.events.ReportedEvent
import org.zooway.control.events.string
import org.zooway.control.events.uuidOrNull
import org.zooway.control.observability.storedHttpStatus
import org.zooway.control.taskconcurrency.releaseTaskConcurrency
import org.zooway.control.tasks.store.lockExpiredMediaTasks
import org.zooway.control.tasks.store.rejectUnsentMediaTasks
import org.zooway.control.tasks.store.reviewExpiredMediaTasks
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Repository
import tools.jackson.databind.node.ObjectNode

@Repository
internal class MediaBatchRepo(private val db: JdbcTemplate) {
    fun mediaItemReceipt(event: ReportedEvent): String? {
        val request = uuidOrNull(event.requestId) ?: return null
        val attempt = uuidOrNull(event.attemptId) ?: return null
        val data = event.data
        val row = db.queryForList("""SELECT h.accounting_mode FROM media_batch_item i JOIN media_batch h ON i.batch_id=h.id
            WHERE i.request_id=? AND i.attempt_id=? AND h.team_id::text=? AND i.api=? AND i.public_model=? AND i.endpoint_id=?
            AND i.task_path='' AND NOT i.deleted AND NOT h.deleted FOR UPDATE OF i""",String::class.java,request,attempt,
            data.string("teamId"),data.string("api"),data.string("publicModel"),data.string("endpointId")).singleOrNull() ?: return null
        if (row!="full") db.update("""UPDATE media_batch_item SET provider_receipt=jsonb_build_object('reason',?::text,'httpStatus',?::integer),
            last_update_time=clock_timestamp() WHERE request_id=? AND provider_receipt='{}'""",data.string("reason"),data.storedHttpStatus(),request)
        return row
    }

    fun accountingMode(id: UUID, attempt: UUID) = db.batchAccountingMode(id, attempt)

    // Both admission and expiration lock the child before the native task. Independent model requests have no child.
    fun mediaClaimEligible(request: UUID, attempt: UUID, dispatching: Boolean): Boolean {
        val eligible = db.query("""SELECT state='claimed' AND attempt_id=? AND queue_deadline>clock_timestamp()
            FROM media_batch_item WHERE request_id=? FOR UPDATE""", { r,_ -> r.getBoolean(1) }, attempt, request).singleOrNull() ?: return true
        if (eligible && dispatching) db.update("""UPDATE media_batch_item SET state='executing',last_update_time=clock_timestamp()
            WHERE request_id=?""", request)
        return eligible
    }

    fun register(proposed: UUID, team: UUID, batch: MediaBatch.Submission<ObjectNode>) =
        db.update("""INSERT INTO media_batch(id,team_id,api_key_id,idempotency_key,fingerprint,accounting_mode)
            $MEDIA_BATCH_KEY_SOURCE
            ON CONFLICT(team_id,idempotency_key) DO NOTHING""", proposed, batch.idempotencyKey(), batch.fingerprint(), BillingMode.current.wire, team, batch.keyId()) == 1

    fun insertItems(rows: List<Array<Any>>) {
        db.batchUpdate("""INSERT INTO media_batch_item(request_id,attempt_id,batch_id,position,custom_id,api,public_model,endpoint_id,
            task_path,body,state,http_status,error,queue_deadline) VALUES (?,?,?,?,?,?,?,?,?,?::jsonb,?,?,?,now()+? * interval '1 millisecond')""",
            rows)
    }

    fun existing(team: UUID, key: String) = db.existingMediaBatch(team, key)
    fun receipt(request: UUID) = db.syncReceipt(request)

    fun <T : Any> claim(leaseMs: Long, row: RowMapper<T>): T? {
        // Only an expired pre-dispatch claim can change hands. A registered native task has its own recovery worker.
        return db.query("""WITH due AS (SELECT i.request_id FROM media_batch_item i
            JOIN media_batch h ON h.id=i.batch_id AND NOT h.deleted WHERE NOT i.deleted AND
            i.state IN ('queued','claimed') AND i.queue_deadline>now() AND i.expires_at<=now() AND
            $MEDIA_ITEM_WITHOUT_TASK
            ORDER BY coalesce(nullif(i.expires_at,TIMESTAMPTZ 'epoch'),i.create_time),i.batch_id,i.position LIMIT 1 FOR UPDATE OF i SKIP LOCKED)
            UPDATE media_batch_item i SET last_update_time=clock_timestamp(), state='claimed',attempt_id=?,
                started_at=date_trunc('milliseconds',clock_timestamp()),
                expires_at=now()+? * interval '1 millisecond' FROM due,media_batch h
            WHERE i.request_id=due.request_id AND h.id=i.batch_id AND NOT h.deleted
            RETURNING i.request_id,i.attempt_id,h.team_id,h.api_key_id,i.started_at,i.api,i.public_model,i.endpoint_id,i.body""",
            row, UuidV7.create(), leaseMs).singleOrNull()
    }

    fun lockDispatch(item: UUID, attempt: UUID, input: WalletReservation.Request) =
        db.query("""SELECT h.accounting_mode FROM media_batch_item i
            JOIN media_batch h ON h.id=i.batch_id WHERE i.request_id=? AND i.attempt_id=? AND i.task_path='' AND i.state='claimed'
            AND i.api=? AND i.public_model=? AND i.endpoint_id=? AND i.started_at=? AND h.team_id=? AND h.api_key_id=?
            AND i.expires_at>clock_timestamp() AND i.queue_deadline>clock_timestamp() AND NOT i.deleted AND NOT h.deleted FOR UPDATE OF i""", { r,_ -> r.getString(1) },item,attempt,input.api(),
            input.publicModel(),input.endpointIds().single(),java.sql.Timestamp.from(input.acceptedAt()),input.teamId(),input.keyId()).singleOrNull()

    fun startDispatch(item: UUID) =
        db.update("""UPDATE media_batch_item SET state='executing',last_update_time=clock_timestamp()
            WHERE request_id=? AND queue_deadline>clock_timestamp() AND expires_at>clock_timestamp()""",item)

    fun defer(item: UUID, attempt: UUID) {
        // Only a confirmed pre-dispatch quota rejection may requeue. Rotate its attempt so a late HTTP replay cannot
        // move a later worker's in-flight generation back to the queue. The child and original API Key stay fixed.
        db.update("""UPDATE media_batch_item i SET last_update_time=clock_timestamp(), state='queued',attempt_id=?,started_at=DEFAULT,expires_at=now()+interval '15 seconds'
            WHERE request_id=? AND attempt_id=? AND state='claimed' AND NOT deleted AND
            $MEDIA_ITEM_WITHOUT_TASK""", UuidV7.create(), item, attempt)
    }

    fun markUnknown(item: UUID, done: MediaBatch.Completion<ObjectNode>) {
        db.update("""UPDATE media_batch_item SET expires_at=least(expires_at,now()),http_status=?,error=?,
            last_update_time=clock_timestamp() WHERE request_id=? AND attempt_id=? AND state='executing' AND NOT deleted""",
            done.status(),done.error().orEmpty().take(1024),item,done.attemptId())
    }

    fun complete(item: UUID, done: MediaBatch.Completion<ObjectNode>, success: Boolean, result: String?) =
        db.queryForList("""UPDATE media_batch_item i SET last_update_time=clock_timestamp(), state=CASE WHEN ? THEN
                CASE WHEN task_path='' THEN 'succeeded' ELSE 'accepted' END
                ELSE 'failed' END,
            result=CASE WHEN task_path='' THEN coalesce(?::jsonb,'{}') ELSE '{}' END,http_status=?,error=?,body=DEFAULT
            FROM media_batch h WHERE i.batch_id=h.id AND NOT h.deleted AND i.request_id=? AND i.attempt_id=?
                AND (i.state IN ('executing','review') OR (i.state='claimed' AND NOT ? AND i.queue_deadline>now())) AND NOT i.deleted
            RETURNING i.started_at,i.api,i.public_model,i.endpoint_id,i.task_path,i.state,h.team_id,h.accounting_mode""",
            success, result, done.status(),
            done.error()?.take(1024).orEmpty(), item, done.attemptId(), done.dispatched()).singleOrNull()

    fun lockExpiredItems() =
        db.query("""SELECT request_id,state,endpoint_id FROM media_batch_item WHERE NOT deleted AND
            ((state IN ('queued','claimed') AND queue_deadline<=now()) OR (state='executing' AND expires_at<=now()))
            ORDER BY request_id LIMIT 64 FOR UPDATE SKIP LOCKED""", { r,_ -> Triple(r.getObject(1,UUID::class.java),r.getString(2),r.getString(3)) })

    fun failExpiredItems(ids: List<UUID>) {
        db.update("""UPDATE media_batch_item SET state='failed',http_status=504,error='Queue deadline expired before dispatch',
            body=DEFAULT,last_update_time=clock_timestamp() WHERE request_id=ANY(?::uuid[])""",ids.toTypedArray())
    }

    fun reviewItems(ids: Array<UUID>, reasons: Array<String>) {
        db.update("""UPDATE media_batch_item m SET state='review',reviewed_at=now(),body=DEFAULT,
            http_status=CASE WHEN http_status=-1 THEN 504 ELSE http_status END,error=i.reason,last_update_time=clock_timestamp()
            FROM unnest(?::uuid[],?::text[]) i(id,reason) WHERE m.request_id=i.id""",ids,reasons)
    }

    // A synchronous PUT and a Protocol report can each have already resolved the original native creation.
    fun restoreNativeItems(requests: List<UUID>) = db.query("""UPDATE media_batch_item i SET
        state=CASE WHEN b.upstream_id<>'' THEN 'accepted' WHEN b.task_status='rejected' THEN 'failed' ELSE i.state END,
        http_status=CASE WHEN b.upstream_id<>'' THEN 200 WHEN b.task_status='rejected' THEN coalesce(nullif(a.provider_status,-1),502) ELSE i.http_status END,
        error=CASE WHEN b.task_status='rejected' THEN coalesce(nullif(a.provider_message,''),'Media creation rejected') ELSE '' END,
        body=DEFAULT,expires_at=b.poll_deadline,last_update_time=clock_timestamp()
        $MEDIA_ITEM_RECOVERY_SOURCE RETURNING i.request_id""",
        { r,_ -> r.getObject(1,UUID::class.java) },requests.toTypedArray()).toSet()

    fun <T : Any> lockExpiredMediaTasks(row: RowMapper<T>) = db.lockExpiredMediaTasks(row)
    fun <T : Any> reviewExpiredMediaTasks(ids: Array<UUID>, row: RowMapper<T>) = db.reviewExpiredMediaTasks(ids, row)
    fun rejectUnsentMediaTasks(requests: List<UUID>) = db.rejectUnsentMediaTasks(requests)
    fun releaseUnsent(requests: List<UUID>) = releaseTaskConcurrency(db, requests, "not_dispatched")
    fun releaseUnsentMediaHolds(requests: List<UUID>) = db.releaseUnsentMediaHolds(requests)
    fun reviewTimedOutMedia(requests: Array<String>) = db.reviewTimedOutMedia(requests)
    fun queueMediaTimeouts(events: Array<String>, messages: Array<String>) = db.queueMediaTimeouts(events, messages)
}
