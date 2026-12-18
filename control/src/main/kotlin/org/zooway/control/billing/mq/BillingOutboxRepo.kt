package org.zooway.control.billing.mq

import org.zooway.common.billing.mq.BillingMqMessage
import java.time.Duration
import java.time.LocalDate
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

internal data class OutboxClaim(val day: LocalDate, val seq: Long, val message: BillingMqMessage)

@Component
@ConditionalOnProperty(name=["zooway.storage-mode"], havingValue="mq")
internal class BillingOutboxRepo(private val db: JdbcTemplate) {
    fun synchronousCommit() = db.execute("SET LOCAL synchronous_commit = on")

    // A key's concurrent fallback transactions must commit in assigned sequence order.
    fun lockPartition(key: String) {
        db.query("SELECT pg_advisory_xact_lock(hashtextextended(?,0))", { _,_ -> Unit },key)
    }

    fun originalDay(eventId: String): LocalDate? =
        db.query("SELECT outbox_day FROM billing_mq_outbox WHERE event_id=? ORDER BY seq LIMIT 1",
            { r,_ -> r.getObject(1, LocalDate::class.java) },eventId).firstOrNull()

    fun insert(day: LocalDate, m: BillingMqMessage, raw: ByteArray): Int =
        db.update("""INSERT INTO billing_mq_outbox(outbox_day,event_id,request_id,attempt_id,service,event_type,partition_key,payload,digest)
                VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT (outbox_day,event_id) DO NOTHING""",day,m.eventId,m.requestId,m.attemptId,
            m.service,m.eventType,m.partitionKey,raw,m.digest)

    fun prior(day: LocalDate, eventId: String): Triple<String,String,ByteArray> =
        db.query("""SELECT digest,partition_key,payload FROM billing_mq_outbox WHERE outbox_day=? AND event_id=?""",
            { r,_ -> Triple(r.getString(1),r.getString(2),r.getBytes(3)) },day,eventId).single()

    // Claim at most one head per key. Competing Controls skip locked heads, never their successors.
    // The short DB transaction ends before any broker calls; an abandoned claim becomes eligible after its lease.
    fun claim(token: String, timeoutMs: Long, limit: Int): List<OutboxClaim> =
        db.query("""WITH heads AS (
            SELECT o.outbox_day,o.seq FROM billing_mq_outbox o WHERE NOT o.sent AND NOT o.deleted AND o.claim_until<=clock_timestamp()
            AND NOT EXISTS (SELECT FROM billing_mq_outbox p WHERE p.partition_key=o.partition_key AND p.seq<o.seq AND NOT p.sent AND NOT p.deleted)
            ORDER BY o.seq LIMIT ? FOR UPDATE OF o SKIP LOCKED)
            UPDATE billing_mq_outbox o SET claim_id=?,claim_until=clock_timestamp()+?*interval '1 millisecond',last_update_time=clock_timestamp()
            FROM heads h WHERE o.outbox_day=h.outbox_day AND o.seq=h.seq RETURNING o.*""",
            { r,_ -> OutboxClaim(r.getObject("outbox_day",LocalDate::class.java),r.getLong("seq"),
                BillingMqMessage(r.getString("event_id"),r.getString("partition_key"),r.getString("request_id"),r.getString("attempt_id"),
                    r.getString("service"),r.getString("event_type"),r.getBytes("payload"))) },limit,token,timeoutMs*2+3000)

    fun sample(freshFor: Duration): OutboxWatermark.Sample {
        db.execute("SET LOCAL statement_timeout = '3s'")
        // A no-row UPDATE verifies a writable connection without manufacturing an outbox receipt.
        db.update("UPDATE ONLY billing_mq_outbox SET sent=sent WHERE false")
        return db.query("""SELECT (now() AT TIME ZONE 'UTC')::date AS day,count(*) AS n,
                count(*) FILTER (WHERE outbox_day=(now() AT TIME ZONE 'UTC')::date) AS daily,min(create_time) AS oldest,
                has_table_privilege('billing_mq_outbox','INSERT') AND
                has_sequence_privilege(pg_get_serial_sequence('billing_mq_outbox','seq'),'USAGE') AND
                to_regclass('billing_mq_outbox_d_'||to_char(now() AT TIME ZONE 'UTC','YYYYMMDD')) IS NOT NULL AS writable
                FROM billing_mq_outbox WHERE NOT sent AND NOT deleted""") { r,_ ->
            OutboxWatermark.Sample(r.getObject("day",LocalDate::class.java),r.getLong("n"),r.getLong("daily"),
                r.getTimestamp("oldest")?.toInstant(),r.getBoolean("writable"),System.nanoTime()+freshFor.toNanos())
        }.single()
    }

    fun confirm(day: LocalDate, sequences: Array<Long>, claim: String): Int =
        db.update("""UPDATE billing_mq_outbox SET sent=true,claim_id='',claim_until='epoch',last_update_time=clock_timestamp()
            WHERE outbox_day=? AND seq=ANY(?::bigint[]) AND claim_id=? AND NOT sent AND NOT deleted""",
            day,sequences,claim)
}
