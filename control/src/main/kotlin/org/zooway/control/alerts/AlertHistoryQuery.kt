package org.zooway.control.alerts

import org.zooway.common.i18n.uiText
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

private const val mediaTimeoutHistory = """SELECT submission_request_id AS request_id,timed_out_at AS time,endpoint_id
    FROM async_task_resource WHERE kind='media' AND timed_out_at>TIMESTAMPTZ 'epoch' AND NOT deleted
    UNION ALL SELECT request_id,reviewed_at,endpoint_id FROM media_batch_item WHERE reviewed_at>TIMESTAMPTZ 'epoch' AND NOT deleted"""

@Component
internal class AlertHistoryQuery(private val db: JdbcTemplate) {
    fun rules() = db.query("""SELECT r.*, CASE WHEN r.id='rule-batch-timeout' THEN (SELECT count(*) FROM async_task_resource
        WHERE kind='batch' AND timed_out_at>TIMESTAMPTZ 'epoch' AND timed_out_at>=now()-interval '24 hours' AND NOT deleted)
        WHEN r.id='rule-media-timeout' THEN (SELECT count(DISTINCT request_id) FROM ($mediaTimeoutHistory) m WHERE m.time>=now()-interval '24 hours')
        ELSE (SELECT count(DISTINCT event_key) FROM alert_delivery d WHERE d.rule_id=r.id
        AND NOT d.deleted AND d.create_time>=now()-interval '24 hours') END AS n FROM alert_rule r WHERE NOT deleted ORDER BY r.id""") { r,_ ->
        val id = r.getString("id")
        val metric = alertMetrics.getValue(id)
        AlertRule(id,uiText(metric.first),metric.second,r.getString("severity"),r.getBoolean("enabled"),
            (r.getArray("channel_ids").array as Array<*>).map { it as String },r.getBigDecimal("threshold"),
            r.getBigDecimal("secondary_threshold"),r.getLong("n"))
    }

    fun history() = db.queryForList("""SELECT * FROM (SELECT d.id,d.create_time AS time,d.rule_id AS "ruleId",d.severity,c.name AS "channelName",
        d.summary,d.status AS delivery FROM alert_delivery d JOIN alert_channel c ON c.id=d.channel_id
        WHERE NOT d.deleted
        UNION ALL SELECT b.submission_request_id,b.timed_out_at,'rule-batch-timeout','warn','Control',
        format(?::text,b.id,b.endpoint_id),'recorded'
        FROM async_task_resource b WHERE b.kind='batch' AND b.timed_out_at>TIMESTAMPTZ 'epoch' AND NOT b.deleted
        AND NOT EXISTS (SELECT FROM alert_delivery d WHERE d.event_key='batch-timeout/'||b.submission_request_id::text AND NOT d.deleted)
        UNION ALL SELECT m.request_id,min(m.time),'rule-media-timeout','warn','Control',
            format(?::text,m.endpoint_id,m.request_id),'recorded' FROM ($mediaTimeoutHistory) m
        WHERE NOT EXISTS (SELECT FROM alert_delivery d WHERE d.event_key='media-timeout/'||m.request_id::text AND NOT d.deleted)
        GROUP BY m.request_id,m.endpoint_id
        ) events ORDER BY time DESC,id LIMIT 200""", uiText("alert.batchHistory", "%s", "%s"),
        uiText("alert.mediaHistory", "%s", "%s")).map { row ->
        val rule = row["ruleId"].toString()
        val label = alertMetrics[rule]?.first
        row + mapOf("ruleName" to uiText(label ?: "alert.testLabel"),
            "summary" to alertSummary(rule, row["summary"].toString()))
    }

    fun list(): List<Map<String,Any?>> = db.queryForList("""SELECT c.id,c.name,c.kind,c.display_target AS target,c.enabled,
        d.sent_at AS "lastSentAt",coalesce(CASE d.status WHEN 'delivered' THEN 'ok' ELSE d.status END,'idle') AS "lastStatus"
        FROM alert_channel c LEFT JOIN LATERAL (SELECT sent_at,status FROM alert_delivery WHERE channel_id=c.id
            AND NOT deleted ORDER BY create_time DESC LIMIT 1) d ON true WHERE NOT c.deleted ORDER BY c.name,c.id""")

    fun target(channel: String): AlertTarget? =
        db.query("SELECT kind,encrypted_target,enabled FROM alert_channel WHERE id=? AND NOT deleted",
            { r,_ -> AlertTarget(r.getString(1),r.getBytes(2),r.getBoolean(3)) },channel).singleOrNull()

    fun enabled(id: String): Boolean =
        db.queryForObject("SELECT EXISTS(SELECT FROM alert_channel WHERE id=? AND enabled AND NOT deleted)",Boolean::class.java,id)!!

    fun channelCount(ids: Array<String>) =
        db.queryForObject("SELECT count(*) FROM alert_channel WHERE id=ANY(?::text[]) AND NOT deleted",Int::class.java,ids)
}
