package org.zooway.control.billing.wallet

import org.zooway.control.accounts.store.DIAGNOSTIC_TEAM_IDS
import org.zooway.control.config.BillingAlertSettings
import org.zooway.control.http.badInput
import java.sql.Timestamp
import java.time.Instant
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

internal data class BillingAlertSnapshot(
    val checkedAt: Instant, val holdAlertAfterSeconds: Long, val reportStallAfterSeconds: Long,
    val frozenTeams: List<Map<String, Any?>>, val stalledReporters: List<Map<String, Any?>>,
    val mqStatus: org.zooway.common.billing.mq.BillingMqStatus? = null,
)

@Component
internal class BillingAlertQuery(
    private val db: JdbcTemplate,
    alertSettings: BillingAlertSettings,
    private val mq: org.zooway.common.billing.mq.BillingMqStatusSource? = null,
) {
    private val holdAfter = alertSettings.holdAlertAfter
    private val stallAfter = alertSettings.reportStallAfter

    init {
        require(holdAfter.seconds >= 1 && stallAfter.seconds >= 1) { "Billing alert thresholds must be at least one second" }
    }

    fun snapshot(limit: Int, offset: Int, now: Instant = Instant.now()): BillingAlertSnapshot {
        if (limit !in 1..200 || offset < 0) badInput("Expected limit 1..200 and a nonnegative offset")
        return BillingAlertSnapshot(now, holdAfter.seconds, stallAfter.seconds,
            frozenTeams(now, limit, offset), stalledReporters(now, limit, offset), mq?.status())
    }

    private fun frozenTeams(now: Instant, limit: Int, offset: Int): List<Map<String, Any?>> = db.queryForList("""
        WITH overdue AS (
            SELECT h.hold_team_id AS team_id,h.request_id,h.hold_amount,h.hold_native_billing_id AS native_billing_id,
                h.hold_gateway_instance AS gateway_instance,h.hold_created_at AS create_time,sum(h.hold_amount) OVER (PARTITION BY h.hold_team_id) AS overdue_amount,
                count(*) OVER (PARTITION BY h.hold_team_id) AS requests,
                row_number() OVER (PARTITION BY h.hold_team_id ORDER BY h.hold_created_at,h.request_id) AS position
            FROM billing_request h WHERE h.hold_wallet_backed AND h.hold_state IN ('held','review') AND h.hold_amount>0
                AND NOT h.hold_deleted AND NOT h.deleted AND h.hold_created_at<=?
        )
        SELECT t.id AS "teamId",t.name AS "teamName",w.currency,w.reserved AS "totalFrozen",o.overdue_amount AS "overdueAmount",
            t.id IN $DIAGNOSTIC_TEAM_IDS AS "diagnosticTeam",
            o.requests AS "requestCount",o.create_time AS "oldestFrozenAt",o.request_id AS "oldestRequestId",
            o.hold_amount AS "oldestHoldAmount",o.gateway_instance AS "oldestGatewayInstance",b.sale_status AS "oldestSaleStatus",
            floor(extract(epoch FROM (?::timestamptz-o.create_time)))::bigint AS "oldestAgeSeconds",count(*) OVER () AS "affectedTeams"
        FROM overdue o JOIN account_team t ON t.id=o.team_id AND NOT t.deleted
            JOIN billing_wallet w ON w.team_id=o.team_id AND NOT w.deleted
            LEFT JOIN billing_request b ON b.request_id=coalesce(nullif(o.native_billing_id,''),o.request_id) AND NOT b.deleted
        WHERE o.position=1 ORDER BY o.create_time,t.id LIMIT ? OFFSET ?
        """, Timestamp.from(now.minus(holdAfter)), Timestamp.from(now), limit, offset)

    private fun stalledReporters(now: Instant, limit: Int, offset: Int): List<Map<String, Any?>> = db.queryForList("""
        SELECT role,instance,count(*) AS "stalledSegments",sum(observed_offset-confirmed_offset) AS "knownPendingBytes",
            min(pending_since) AS "stalledSince",floor(extract(epoch FROM (?::timestamptz-min(pending_since))))::bigint AS "stalledSeconds",
            count(*) OVER () AS "affectedReporters"
        FROM report_source WHERE stream='billing' AND NOT deleted AND pending_since<>TIMESTAMPTZ 'epoch' AND pending_since<=?
        GROUP BY role,instance ORDER BY min(pending_since),role,instance LIMIT ? OFFSET ?
        """, Timestamp.from(now), Timestamp.from(now.minus(stallAfter)), limit, offset)
}
