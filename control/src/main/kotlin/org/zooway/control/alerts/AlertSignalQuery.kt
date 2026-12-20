package org.zooway.control.alerts

import org.zooway.common.i18n.uiText
import org.zooway.common.billing.mq.BillingMqStatusSource
import org.zooway.control.observability.nodes.LATEST_NODE_SAMPLES
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

@Component
internal class AlertSignalQuery(
    private val db: JdbcTemplate,
    private val mq: BillingMqStatusSource? = null,
) {
    fun find(rule: AlertRule, now: Instant): List<AlertHit> = when (rule.id) {
        "rule-5xx" -> db.query("""WITH recent AS (SELECT g.request_id,g.http_status,
            coalesce(nullif(g.route_stats->g.attempt_id->>'endpointId',''),r.endpoint_id,
                nullif(g.attempt_stats->g.attempt_id->>'endpointId','')) AS endpoint_id FROM report_model_request g
            LEFT JOIN LATERAL (SELECT nullif(endpoint_id,'') AS endpoint_id FROM report_trace_event e WHERE NOT e.deleted AND e.service='gateway'
            AND e.event_name='gateway_route_selected' AND e.request_id=g.request_id AND e.attempt_id=g.attempt_id
            AND e.event_day BETWEEN (now() AT TIME ZONE 'UTC')::date-1 AND (now() AT TIME ZONE 'UTC')::date
            ORDER BY e.occurred_at DESC LIMIT 1) r ON NOT jsonb_exists(g.route_stats,g.attempt_id)
            WHERE g.finished AND NOT g.deleted AND g.http_status>=100
            AND g.occurred_at BETWEEN now()-interval '5 minutes' AND now())
            SELECT CASE WHEN grouping(endpoint_id)=1 THEN 'all' ELSE endpoint_id END AS station,
            100.0*count(*) FILTER (WHERE http_status BETWEEN 500 AND 599)/nullif(count(*),0) AS rate
            FROM recent GROUP BY GROUPING SETS((),(endpoint_id)) HAVING (grouping(endpoint_id)=1 OR endpoint_id IS NOT NULL)
            AND 100.0*count(*) FILTER (WHERE http_status BETWEEN 500 AND 599)>?*count(*)""",
            { r,_ -> AlertHit(r.getString(1),uiText("alert.errors", r.getString(1), r.getBigDecimal(2).setScale(2,java.math.RoundingMode.HALF_UP))) },rule.limit)
        "rule-hold" -> db.query("""SELECT hold_team_id,count(*) FROM billing_request WHERE NOT deleted AND NOT hold_deleted
            AND hold_state IN ('held','review') AND hold_amount>0 AND hold_created_at<now()-(? * interval '1 minute') GROUP BY hold_team_id""",
            { r,_ -> AlertHit(r.getString(1),uiText("alert.overdue", r.getString(1), r.getLong(2), rule.limit)) },rule.limit)
        "rule-report" -> db.query("""SELECT role,instance,sum(observed_offset-confirmed_offset) FROM report_source
            WHERE NOT deleted AND stream='billing' AND pending_since<>TIMESTAMPTZ 'epoch' AND pending_since<now()-(? * interval '1 second') GROUP BY role,instance""",
            { r,_ -> AlertHit("${r.getString(1)}/${r.getString(2)}",uiText("alert.backlog", r.getString(1), r.getString(2), r.getLong(3))) },rule.limit) + listOfNotNull(mq?.status()?.takeIf {
                it.state == "unavailable" || it.state != "healthy" && it.degradedSeconds.toBigDecimal() >= rule.limit
            }?.let { AlertHit("billing-mq",uiText("alert.mq", it.state, it.degradedSeconds, it.pendingCount)) })
        "rule-netty" -> db.query("""SELECT boot_id,pinned,pending FROM (SELECT boot_id,
            (data #>> '{netty,allocator,pinnedDirectMb}')::numeric AS pinned,
            (data #>> '{netty,eventLoop,pendingTasks}')::bigint AS pending FROM ($LATEST_NODE_SAMPLES) samples
            WHERE coalesce((data->>'onlineUntil')::timestamptz,sampled_at+interval '45 seconds')>=?) latest
            WHERE pinned>? OR pending>?""",
            { r,_ -> AlertHit(r.getString(1),uiText("alert.eventLoop", r.getString(1), r.getObject(2), r.getObject(3))) },
            Timestamp.from(now.minus(Duration.ofDays(3))), Timestamp.from(now), Timestamp.from(now),
            rule.limit, rule.secondaryLimit.takeIf { it.signum() >= 0 } ?: BigDecimal(15))
        else -> emptyList()
    }

    fun currencies(runway: Boolean) =
        db.queryForList(if (runway) "SELECT DISTINCT currency FROM billing_wallet WHERE NOT deleted"
            else """SELECT sale_currency FROM billing_request WHERE NOT deleted AND sale_currency IS NOT NULL
                AND accepted_at>=now()-interval '7 days' UNION SELECT purchase_currency FROM billing_attempt WHERE NOT deleted
                AND purchase_currency IS NOT NULL AND started_at>=now()-interval '7 days'""",String::class.java)
}
