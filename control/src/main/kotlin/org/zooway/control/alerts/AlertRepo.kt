package org.zooway.control.alerts

import org.zooway.common.routing.ChannelRouting.Cause
import org.zooway.common.i18n.uiText
import org.zooway.control.db.ReceiptRows
import org.zooway.control.routing.scope.CHANNEL_TARGETS
import org.zooway.control.routing.scope.ChannelCooldown
import java.time.Instant
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

/** All scope changes and their notifications commit together. The regular worker delivers after commit. */
internal fun queueChannelAlerts(db: JdbcTemplate, changes: List<ChannelCooldown>) {
    val alerts = changes.mapNotNull { change ->
        val rule = when (change.cause) {
            Cause.CREDENTIAL -> "rule-provider-credential"
            Cause.BILLING -> "rule-provider-billing"
            Cause.PERMISSION -> "rule-provider-permission"
            else -> return@mapNotNull null
        }
        listOf("$rule/${change.scope}/${change.epoch}",rule,uiText(alertMetrics.getValue(rule).first),
            change.scope,Instant.ofEpochMilli(change.until).toString())
    }
    if (alerts.isEmpty()) return
    val rows = ReceiptRows("text,text,text,text,text",alerts)
    db.update("""WITH targets AS $CHANNEL_TARGETS
        INSERT INTO alert_delivery(event_key,rule_id,channel_id,severity,summary)
        SELECT v.event_key,r.id,c.id,r.severity,format(?::text,v.label,coalesce((
            SELECT string_agg(id,', ' ORDER BY id) FROM (SELECT id FROM targets target
            WHERE credential_scope=v.scope OR endpoint_scope=v.scope ORDER BY id LIMIT 10) affected
        ),v.scope),v.until_text)
        FROM unnest(${rows.bindings}) v(event_key,rule,label,scope,until_text)
        JOIN alert_rule r ON r.id=v.rule AND r.enabled AND NOT r.deleted
        JOIN alert_channel c ON c.id=ANY(r.channel_ids) AND c.enabled AND NOT c.deleted
        ON CONFLICT(event_key,channel_id) DO NOTHING""",uiText("alert.cooldown", "%s", "%s", "%s"), *rows.args)
}

internal fun JdbcTemplate.queueBatchTimeouts(events: Array<String>, messages: Array<String>) =
    update("""INSERT INTO alert_delivery(event_key,rule_id,channel_id,severity,summary)
        SELECT i.event,r.id,c.id,r.severity,i.message FROM alert_rule r JOIN alert_channel c ON c.id=ANY(r.channel_ids)
        CROSS JOIN unnest(?::text[],?::text[]) i(event,message)
        WHERE r.id='rule-batch-timeout' AND r.enabled AND NOT r.deleted AND c.enabled AND NOT c.deleted
        ORDER BY i.event,c.id ON CONFLICT(event_key,channel_id) DO NOTHING""", events, messages)

internal fun JdbcTemplate.queueMediaTimeouts(events: Array<String>, messages: Array<String>) =
    update("""INSERT INTO alert_delivery(event_key,rule_id,channel_id,severity,summary)
        SELECT i.event,r.id,c.id,r.severity,i.message FROM alert_rule r JOIN alert_channel c ON c.id=ANY(r.channel_ids)
        CROSS JOIN unnest(?::text[],?::text[]) i(event,message)
        WHERE r.id='rule-media-timeout' AND r.enabled AND NOT r.deleted AND c.enabled AND NOT c.deleted
        ORDER BY i.event,c.id ON CONFLICT(event_key,channel_id) DO NOTHING""", events, messages)

@Repository
internal class AlertRepo(private val db: JdbcTemplate) {
    fun queueChannelAlerts(changes: List<ChannelCooldown>) = queueChannelAlerts(db, changes)

    fun updateMasked(id: String, name: String, input: AlertChannelInput): Int =
        db.update("""UPDATE alert_channel SET last_update_time=clock_timestamp(), name=?,kind=?,enabled=? WHERE id=? AND display_target=? AND NOT deleted""",
            name,input.kind,input.enabled,id,input.target)

    fun save(id: String, name: String, input: AlertChannelInput, encrypted: ByteArray, displayTarget: String) {
        db.update("""INSERT INTO alert_channel(id,name,kind,encrypted_target,display_target,enabled) VALUES (?,?,?,?,?,?)
            ON CONFLICT(id) DO UPDATE SET last_update_time=clock_timestamp(), name=excluded.name,kind=excluded.kind,encrypted_target=excluded.encrypted_target,
                display_target=excluded.display_target,enabled=excluded.enabled,deleted=false""",
            id,name,input.kind,encrypted,displayTarget,input.enabled)
    }

    fun updateRule(id: String, input: AlertRuleInput, ids: Array<String>) {
        db.update("""UPDATE alert_rule SET last_update_time=clock_timestamp(), enabled=?,channel_ids=?,severity=?,threshold=coalesce(?,threshold),
            secondary_threshold=coalesce(?,secondary_threshold) WHERE id=? AND NOT deleted""",
            input.enabled,ids,input.severity,input.limit,input.secondaryLimit,id)
    }

    fun claimMinute(id: String, minute: Long): Int =
        db.update("UPDATE alert_rule SET last_update_time=clock_timestamp(), last_scan_minute=? WHERE id=? AND enabled AND NOT deleted AND last_scan_minute<?",
            minute,id,minute)

    fun enqueueHits(rule: AlertRule, hits: List<AlertHit>, now: Instant) {
        db.update("""INSERT INTO alert_delivery(event_key,rule_id,channel_id,severity,summary)
            SELECT hit.event,?,c.id,?,hit.message FROM unnest(?::text[],?::text[]) hit(event,message)
            CROSS JOIN alert_channel c WHERE c.id=ANY(?::text[]) AND c.enabled AND NOT c.deleted
            ORDER BY hit.event,c.id ON CONFLICT(event_key,channel_id) DO NOTHING""",rule.id,rule.severity,
            hits.map { "${rule.id}/${it.subject}/${now.epochSecond / 900}" }.toTypedArray(),
            hits.map { it.description }.toTypedArray(),rule.channelIds.toTypedArray())
    }

    fun enqueue(event: String, rule: String, channel: String, severity: String, message: String): UUID? =
        db.query("""INSERT INTO alert_delivery(event_key,rule_id,channel_id,severity,summary) SELECT ?,?,id,?,?
            FROM alert_channel WHERE id=? AND enabled AND NOT deleted ON CONFLICT(event_key,channel_id) DO NOTHING RETURNING id""",
            { r,_ -> r.getObject(1,UUID::class.java) },event,rule,severity,message,channel).singleOrNull()

    fun expire() {
        db.update("""UPDATE alert_delivery SET last_update_time=clock_timestamp(), status='failed',claim_id=DEFAULT WHERE NOT deleted AND status IN ('sending','pending')
            AND ((rule_id='test' AND create_time<now()-interval '2 minutes') OR (attempts>=3 AND next_attempt<=now()))""")
    }

    fun claim(id: UUID?): AlertDelivery? = db.query("""UPDATE alert_delivery SET last_update_time=clock_timestamp(), status='sending',claim_id=gateway_uuid_v7(),
        attempts=attempts+1,next_attempt=now()+interval '1 minute' WHERE id=(SELECT id FROM alert_delivery
        WHERE NOT deleted AND status IN ('pending','sending') AND attempts<3 AND next_attempt<=now()
        AND ((?::uuid IS NOT NULL AND id=?) OR (?::uuid IS NULL AND rule_id<>'test'))
        ORDER BY next_attempt,id LIMIT 1 FOR UPDATE SKIP LOCKED)
        RETURNING id,claim_id,channel_id,severity,summary,attempts,rule_id""",
        { r,_ -> AlertDelivery(r.getObject(1,UUID::class.java),r.getObject(2,UUID::class.java),r.getString(3),r.getString(4),r.getString(5),
            r.getInt(6),r.getString(7)=="test") },id,id,id).singleOrNull()

    fun finish(row: AlertDelivery, state: String, ok: Boolean) {
        db.update("""UPDATE alert_delivery SET last_update_time=clock_timestamp(), status=?,claim_id=DEFAULT,sent_at=CASE WHEN ? THEN now() ELSE TIMESTAMPTZ 'epoch' END,
            next_attempt=now()+interval '1 minute' WHERE id=? AND claim_id=?""",state,ok,row.id,row.claim)
    }
}
