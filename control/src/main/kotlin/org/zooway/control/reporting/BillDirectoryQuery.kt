package org.zooway.control.reporting

import org.zooway.common.i18n.uiText
import org.zooway.control.catalog.EFFECTIVE_TEAM_MODELS
import org.zooway.control.http.badInput

import org.zooway.control.billing.ledger.BillingEvidenceJournal
import org.zooway.control.billing.reports.CUSTOMER_BILLING_ROW
import org.zooway.control.billing.reports.DELIVERED_ATTEMPT
import org.zooway.control.billing.reports.PERSONAL_CREDITS
import org.zooway.control.billing.reports.customerDelivery
import org.zooway.control.billing.reports.historyWeeks
import org.zooway.control.maintenance.ReportingDatabase
import org.zooway.control.db.billingPageOffset
import org.zooway.control.http.HistoryWindow
import org.zooway.control.http.label
import java.util.UUID
import org.springframework.stereotype.Service
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

private const val PENDING = "NOT IN ('priced','not_billable','waived')"
private const val SALE_PENDING = "$CUSTOMER_BILLING_ROW AND r.sale_status $PENDING"

@Service
internal class BillDirectoryQuery(
    private val reporting: ReportingDatabase,
    mapper: ObjectMapper,
    private val journal: BillingEvidenceJournal = BillingEvidenceJournal(mapper),
) {
    private val purchasesReader = mapper.readerFor(JsonNode::class.java).with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)

    // Use the original payer and Key owner even after revocation. The first posted recharge per
    // personal wallet suffices, regardless of how many later orders preceded the first paid call.
    fun firstPaidUsage(publicModel: String): Map<String,Any?> = reporting.snapshot {
        reporting.jdbc.queryForList("""WITH credits AS (
            SELECT DISTINCT ON (c.team_id) c.team_id,c.payer_id,c.id,c.amount,c.currency,c.create_time
            FROM $PERSONAL_CREDITS c ORDER BY c.team_id,c.create_time,c.id
        ) SELECT true AS confirmed,c.id AS "orderId",c.payer_id AS "payerId",c.team_id AS "teamId",
            c.currency,c.amount,c.create_time AS "creditedAt",r.public_model AS "publicModel",
            r.request_id AS "requestId",r.accepted_at AS "acceptedAt",-e.amount AS "saleAmount",e.create_time AS "debitedAt"
        FROM credits c
        JOIN billing_request r ON r.team_id=c.team_id AND r.accepted_at>c.create_time AND r.sale_currency=c.currency
        JOIN account_api_key k ON k.id=r.key_id AND k.team_id=c.team_id AND k.user_id=c.payer_id AND NOT k.diagnostic
        JOIN billing_attempt a ON $DELIVERED_ATTEMPT
        JOIN billing_wallet_entry e ON e.ledger_week=r.ledger_week AND e.team_id=r.team_id AND e.kind='sale'
            AND e.reference=r.request_id AND e.request_id=r.request_id AND e.amount=-r.sale_amount AND NOT e.deleted
        ${customerDelivery(journal.oldestDay())}
        WHERE r.public_model=? AND NOT r.deleted AND $CUSTOMER_BILLING_ROW AND facts.delivered
          AND r.sale_status='priced' AND r.sale_amount>0 AND r.hold_state IN ('none','settled')
          AND NOT EXISTS (SELECT FROM billing_adjustment x WHERE x.request_id=r.request_id AND x.attempt_id='' AND NOT x.deleted)
          AND NOT EXISTS (SELECT FROM operator_system_state s WHERE s.singleton AND s.diagnostic_team_id=r.team_id AND NOT s.deleted)
        ORDER BY r.accepted_at,e.create_time,r.request_id LIMIT 1""", label(publicModel, 256))
            .singleOrNull() ?: mapOf("confirmed" to false)
    }

    fun bills(teamId: UUID?, window: HistoryWindow?, status: String?, page: Int, size: Int,
              publicModel: String? = null, protocol: String? = null, endpointId: String? = null,
              credentialKind: String? = null, pendingOnly: Boolean = false,
              memberId: UUID? = null, lossEndpoint: String? = null, lossCurrency: String? = null): Map<String,Any?> = reporting.snapshot {
        if (memberId != null && (pendingOnly || teamId == null || publicModel.isNullOrBlank() || protocol.isNullOrBlank()))
            badInput(uiText("pricing.memberFilter"))
        require(window != null || pendingOnly)
        val db = reporting.jdbc
        val skip = billingPageOffset(page,size)
        val where = mutableListOf("NOT r.deleted")
        val args = mutableListOf<Any>()
        val attemptWeeks = if (window == null) "" else {
            val weeks = db.historyWeeks(window)
            where += "r.ledger_week IN $weeks"
            where += "coalesce(nullif(r.accepted_at,TIMESTAMPTZ 'epoch'),r.first_seen_at)>=?"
            where += "coalesce(nullif(r.accepted_at,TIMESTAMPTZ 'epoch'),r.first_seen_at)<?"
            args += window.fromSql
            args += window.toSql
            "a.ledger_week IN $weeks AND "
        }
        fun exact(field: String, value: Any?) {
            if (value == null) return
            where += "$field=?"
            args += value
        }
        if (lossEndpoint != null || lossCurrency != null) {
            if (pendingOnly || publicModel.isNullOrBlank() || lossEndpoint.isNullOrBlank() ||
                lossCurrency?.length != 3 || lossCurrency.any { it !in 'A'..'Z' }) badInput(uiText("recharge.lossFilter"))
            // endpointId still means delivery only. A loss can originate on an earlier attempt.
            where += PERSONAL_REQUEST
            where += """EXISTS (SELECT FROM billing_attempt a WHERE ${attemptWeeks}a.ledger_week=r.ledger_week
                AND a.request_id=r.request_id AND a.endpoint_id=? AND a.purchase_currency=? AND NOT a.deleted)"""
            args += label(lossEndpoint, 256)
            args += lossCurrency
        }
        exact("r.team_id", teamId)
        if (memberId != null) {
            exact("k.user_id", memberId)
            // Only prove current employee delivery. Re-joining can reuse a soft-deleted member row.
            // Without a per-grant start time, stay conservative after membership or grant changes.
            where += """facts.delivered AND r.sale_status='not_billable' AND EXISTS (
                SELECT FROM account_member m JOIN account_team t ON t.id=m.team_id
                JOIN account_user u ON u.id=m.user_id
                JOIN $EFFECTIVE_TEAM_MODELS g ON g.team_id=t.id AND g.model=r.public_model
                WHERE m.team_id=r.team_id AND m.user_id=k.user_id AND m.portal_access AND NOT m.deleted
                  AND u.status='active' AND NOT u.deleted AND t.internal_use AND NOT t.deleted
                  AND t.expires_at>statement_timestamp()
                  AND r.accepted_at>=greatest(m.last_update_time,t.last_update_time))"""
        }
        if (pendingOnly) {
            // Match before paging without multiplying requests. A native handoff suppresses only the sale.
            val sale = if (status == null) "" else " AND r.sale_status=?"
            val purchase = if (status == null) "" else " AND a.purchase_status=?"
            where += """(($SALE_PENDING$sale) OR EXISTS (SELECT FROM billing_attempt a
                WHERE ${attemptWeeks}a.ledger_week=r.ledger_week AND a.request_id=r.request_id
                AND NOT a.deleted AND a.purchase_status $PENDING$purchase))"""
            if (status != null) {
                args += status
                args += status
            }
        } else {
            where += CUSTOMER_BILLING_ROW
            exact("r.sale_status", status)
        }
        exact("r.public_model", publicModel)
        exact("facts.protocol", protocol)
        exact("facts.credential_kind", credentialKind)
        exact("a.endpoint_id", endpointId)
        if (endpointId != null) where += "facts.delivered"
        val targeted = publicModel != null || protocol != null || endpointId != null || credentialKind != null
        if (targeted) where += "k.id IS NOT NULL"
        // A revoked Key retains its team and type. Keep the original unfiltered count and page cheap.
        val joins = """LEFT JOIN account_api_key k ON k.id=r.key_id AND k.team_id=r.team_id AND NOT k.diagnostic
                AND NOT EXISTS(SELECT FROM operator_system_state s WHERE s.singleton AND s.diagnostic_team_id=k.team_id AND NOT s.deleted)
            LEFT JOIN billing_attempt a ON $attemptWeeks$DELIVERED_ATTEMPT
            ${customerDelivery(journal.oldestDay())}"""
        val source = "FROM billing_request r ${if (targeted) joins else ""} WHERE " + where.joinToString(" AND ")
        val count = db.queryForObject("SELECT count(*) $source",Long::class.java,*args.toTypedArray())
        val order = "ORDER BY coalesce(nullif(r.accepted_at,TIMESTAMPTZ 'epoch'),r.first_seen_at) DESC,r.request_id"
        val pageSource = if (targeted) "$source $order LIMIT ? OFFSET ?"
            else "FROM (SELECT r.* $source $order LIMIT ? OFFSET ?) r $joins"
        val rows = db.queryForList("""WITH items AS (SELECT r.*,facts.*,a.endpoint_id $pageSource)
            SELECT r.request_id AS "requestId",r.team_id AS "teamId",r.public_model AS "publicModel",r.accepted_at AS "acceptedAt",
                r.credential_kind AS "credentialKind",r.protocol,r.delivered,
                CASE WHEN r.delivered THEN r.delivered_attempt_id END AS "deliveredAttemptId",
                CASE WHEN r.delivered THEN r.endpoint_id END AS "deliveredEndpointId",
                r.sale_status AS "saleStatus",r.sale_currency AS "saleCurrency",r.sale_amount AS "saleAmount",
                ($SALE_PENDING) AS "pendingSale",
                (SELECT coalesce(sum(amount),0) FROM billing_adjustment x WHERE x.request_id=r.request_id AND x.attempt_id='' AND NOT x.deleted) AS "saleAdjustment",
                coalesce((SELECT jsonb_agg(to_jsonb(p) ORDER BY p.currency NULLS LAST) FROM (SELECT a.purchase_currency AS currency,
                    array_agg(DISTINCT a.purchase_status ORDER BY a.purchase_status) AS statuses,
                    count(*) AS attempts,count(*) FILTER (WHERE a.purchase_status $PENDING) AS "pendingAttempts",
                    count(*) FILTER (WHERE a.purchase_quote->>'priceSource'='DEFAULT_ZERO') AS "defaultZeroAttempts",
                    sum(a.purchase_amount+coalesce((SELECT sum(x.amount) FROM billing_adjustment x WHERE x.request_id=a.request_id
                        AND x.attempt_id=a.attempt_id AND NOT x.deleted),0)) FILTER (WHERE a.purchase_status='priced' AND a.purchase_amount>=0) AS amount
                    FROM billing_attempt a WHERE ${attemptWeeks}a.ledger_week=r.ledger_week AND a.request_id=r.request_id AND NOT a.deleted GROUP BY a.purchase_currency) p),'[]'::jsonb)::text AS purchases
            FROM items r $order""",*(args+listOf(size,skip)).toTypedArray())
        mapOf("total" to count,"items" to rows.map { row ->
            val purchases = purchasesReader.readTree(row["purchases"] as String)
            val sale = row.remove("pendingSale") == true
            row["purchases"] = purchases
            if (memberId != null) row["memberId"] = memberId
            if (pendingOnly) row["pendingSide"] = when {
                !sale -> "purchase"
                purchases.any { it["pendingAttempts"].asLong() > 0 } -> "both"
                else -> "sale"
            }
            row
        })
    }
}
