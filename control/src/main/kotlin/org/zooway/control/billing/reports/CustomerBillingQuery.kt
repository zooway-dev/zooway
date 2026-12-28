package org.zooway.control.billing.reports

import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.GeminiAction
import org.zooway.control.http.HistoryWindow
import org.zooway.control.db.UNASSIGNED_UUID
import org.zooway.control.http.badInput
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.ObjectReader
import tools.jackson.databind.node.ObjectNode

// The original request stays available for wallet reconciliation after its native bill takes over the sale.
internal const val CUSTOMER_BILLING_ROW = "r.hold_native_billing_id=''"

internal const val NON_TEST_ORDER = """NOT o.creem_test_mode AND (o.channel<>'stripe' OR
    NOT starts_with(o.checkout_session_id,'cs_test_') AND NOT starts_with(o.provider_trade_no,'cs_test_'))"""

// A paid order alone is not wallet evidence. A manual retry of an already credited
// callback is harmless, while manual completion of an unpaid order cannot verify checkout.
internal const val PERSONAL_CREDITS = """(
    SELECT o.team_id,o.payer_id,o.id,o.amount,o.currency,c.create_time,o.channel,o.channel_version,
        o.offer_id,o.creem_product_id
    FROM recharge_order o
    JOIN referral_profile p ON p.user_id=o.payer_id AND p.personal_team_id=o.team_id AND NOT p.deleted
    JOIN billing_wallet w ON w.team_id=o.team_id AND w.currency=o.currency AND NOT w.deleted
    JOIN billing_wallet_entry c ON c.kind='recharge' AND c.reference=o.id::text AND c.team_id=o.team_id
        AND c.amount=o.amount AND NOT c.deleted AND c.create_time>=o.paid_at
    WHERE NOT o.deleted AND o.status='paid' AND $NON_TEST_ORDER AND o.amount>0
      AND o.provider_trade_no<>'' AND o.paid_at>timestamptz 'epoch'
      AND (o.channel<>'stripe' OR starts_with(o.provider_trade_no,'cs_live_')
        AND length(o.provider_trade_no)>8 AND o.checkout_session_id IN ('',o.provider_trade_no))
      AND NOT EXISTS (SELECT FROM operator_audit m WHERE m.target_id=o.id::text AND m.target_type='recharge_order'
          AND m.action='recharge.manually_completed' AND m.summary->>'alreadyPaid'='false' AND NOT m.deleted)
)"""

// A team can switch modes. Use the same historical evidence in single receipts and period totals.
internal const val HISTORICAL_BILLING_MODE = """CASE WHEN e.reference IS NOT NULL THEN 'PREPAID'
    WHEN r.hold_deleted THEN ''
    WHEN r.hold_state<>'none' AND (r.hold_wallet_backed OR r.hold_lease_id<>'$UNASSIGNED_UUID') THEN 'PREPAID'
    WHEN r.hold_state<>'none' THEN 'POSTPAID'
    WHEN r.sale_status='priced' AND r.hold_native_billing_id='' AND NOT EXISTS (
        SELECT FROM billing_native_usage n WHERE n.billing_id=r.request_id AND n.bound_hold_request<>'' AND NOT n.deleted
    ) THEN 'POSTPAID' ELSE '' END"""

// Keep the original request's statement window, even when the debit or a correction posts later.
// A priced reservation alone does not prove payment. Corrections must have matching wallet entries.
internal fun JdbcTemplate.teamSettlements(team: UUID, window: HistoryWindow, weeks: String) =
    queryForList("""WITH evidence AS (
        SELECT $HISTORICAL_BILLING_MODE AS mode,r.sale_status,r.sale_amount,r.sale_currency,
            r.hold_state,r.hold_currency,-e.amount AS debit,w.currency AS wallet_currency,
            x.correction,coalesce(x.backed,true) AS backed
        FROM billing_request r
        LEFT JOIN billing_wallet_entry e ON e.ledger_week IN $weeks AND e.ledger_week=r.ledger_week
            AND e.kind='sale' AND e.reference=r.request_id AND e.team_id=r.team_id AND NOT e.deleted
        LEFT JOIN billing_wallet w ON w.team_id=e.team_id AND NOT w.deleted
        LEFT JOIN LATERAL (
            SELECT sum(a.amount) AS correction,bool_and(p.amount IS NOT DISTINCT FROM -a.amount) AS backed
            FROM billing_adjustment a LEFT JOIN billing_wallet_entry p ON p.kind='adjustment'
                AND p.reference=a.id::text AND p.request_id=a.request_id AND p.team_id=r.team_id AND NOT p.deleted
            WHERE a.request_id=r.request_id AND a.attempt_id='' AND NOT a.deleted
        ) x ON true
        WHERE NOT r.deleted AND r.ledger_week IN $weeks AND r.team_id=? AND r.accepted_at>=? AND r.accepted_at<?
            AND r.sale_status<>'not_billable' AND $CUSTOMER_BILLING_ROW
    ), charges AS (
        SELECT coalesce(nullif(sale_currency,''),hold_currency) AS currency,
            CASE WHEN sale_status<>'priced' OR sale_amount<0 OR sale_currency='' OR hold_state NOT IN ('none','settled')
                    OR (hold_currency<>'' AND hold_currency<>sale_currency) THEN 'pending'
                WHEN mode='POSTPAID' THEN 'receivable'
                WHEN mode='PREPAID' AND debit=sale_amount AND wallet_currency=sale_currency AND backed THEN 'debited'
                WHEN mode='PREPAID' AND sale_amount=0 AND correction IS NULL AND debit IS NULL THEN 'free'
                ELSE 'pending' END AS kind,
            CASE WHEN mode='PREPAID' THEN coalesce(debit,0) ELSE sale_amount END + coalesce(correction,0) AS amount
        FROM evidence
    ) SELECT currency,kind,count(*) AS requests,sum(amount) FILTER (WHERE kind<>'pending') AS amount
        FROM charges GROUP BY currency,kind ORDER BY currency,kind""", team, window.fromSql, window.toSql)

// Both the team bill and an individual receipt show only the attempt delivered to the customer.
internal const val DELIVERED_ATTEMPT = """a.ledger_week=r.ledger_week AND a.request_id=r.request_id
    AND a.attempt_id=r.delivered_attempt_id AND NOT a.deleted"""
internal const val DELIVERED_TOKENS = """
    coalesce(a.cache_hit,-1) AS "cacheHitTokens",coalesce(a.cache_miss,-1) AS "cacheMissTokens",
    coalesce(a.cache_write,-1) AS "cacheWriteTokens",coalesce(a.output_tokens,-1) AS "outputTokens"
"""

// Gateway records the inbound path. Holds use the published profile, including on converted requests.
private val chatProfiles = ChatApi.entries.joinToString("\n") {
    "WHEN '${it.path}' THEN '${it.profile}' WHEN '${it.profile}' THEN '${it.profile}'"
}

// Single-attempt sales can drop the receipt JSON. Do not use the recheck defaults as protocol evidence.
// The fallback uses billing_evidence_pkey by request and active day, then the exact outcome fingerprint.
internal fun customerDelivery(oldestDay: LocalDate) = """
    CROSS JOIN LATERAL (SELECT
        CASE WHEN k.playground THEN 'playground' WHEN NOT k.playground THEN 'personal' END AS credential_kind,
        CASE coalesce(nullif(r.outcome_fact->>'api',''),nullif(a.finish_fact->>'api',''),
            CASE WHEN r.hold_team_id=k.team_id AND r.hold_key_id=k.id AND NOT r.hold_deleted
                AND (r.public_model='' OR r.hold_public_model=r.public_model) THEN nullif(r.hold_api,'') END,
            nullif(a.ttft_api,''),
            (SELECT e.payload->>'api' FROM billing_evidence e WHERE octet_length(r.outcome_fingerprint)>0
                AND e.request_id=r.request_id
                AND e.evidence_day>=DATE '$oldestDay' AND e.event='request_outcome' AND e.attempt_key=''
                AND e.fingerprint=r.outcome_fingerprint AND NOT e.deleted LIMIT 1))
            $chatProfiles
            WHEN 'gemini/${GeminiAction.GENERATE.wire}' THEN '${ChatApi.GEMINI.profile}'
            WHEN 'gemini/${GeminiAction.STREAM.wire}' THEN '${ChatApi.GEMINI.profile}'
        END AS protocol,
        coalesce(k.id IS NOT NULL AND r.accepted_at<>TIMESTAMPTZ 'epoch' AND r.public_model<>''
            AND a.public_model=r.public_model AND a.endpoint_id<>'' AND a.usage_status NOT IN ('awaiting_usage','not_billable','conflicting_records')
            AND octet_length(r.outcome_fingerprint)>0 AND octet_length(a.finish_fingerprint)>0
            AND (r.sale_status='priced' OR (r.sale_status NOT IN ('unknown_delivery','conflicting_records')
                AND r.outcome_fact->>'delivery'='delivered' AND r.outcome_fact->>'attemptId'=a.attempt_id)),false) AS delivered
    ) facts"""

internal fun checkBillingPage(limit: Int, offset: Int) {
    if (limit !in 1..200 || offset < 0) badInput("Expected limit 1..200 and a nonnegative offset")
}

internal fun displayRates(node: JsonNode?) {
    if (node !is ObjectNode) return
    for (field in listOf("cacheHit", "cacheMiss", "output", "cacheWrite", "cacheWrite1h")) {
        if (!node.hasNonNull(field)) node.put(field, -1)
    }
}

internal fun JdbcTemplate.teamRequestRows(
    mapper: ObjectMapper,
    auditJson: ObjectReader,
    team: UUID,
    from: Instant,
    to: Instant,
    limit: Int,
    offset: Int,
): List<Map<String, Any?>> {
    val window = HistoryWindow.require(from,to)
    val weeks = historyWeeks(window)
    checkBillingPage(limit, offset)
    val rows = queryForList("""SELECT r.request_id AS "requestId",r.accepted_at AS "acceptedAt",r.public_model AS "publicModel",
        r.sale_status AS status,r.sale_currency AS currency,r.sale_amount AS amount,r.sale_quote,$DELIVERED_TOKENS,
        a.endpoint_id AS "bookedEndpoint",n.request_id AS "sourceRequestId",
        (SELECT coalesce(sum(x.amount),0) FROM billing_adjustment x WHERE x.request_id=r.request_id AND x.attempt_id='' AND NOT x.deleted) AS adjustment
        FROM billing_request r LEFT JOIN billing_attempt a ON a.ledger_week IN $weeks AND $DELIVERED_ATTEMPT
        LEFT JOIN billing_native_usage n ON n.billing_id=r.request_id AND NOT n.deleted
        WHERE NOT r.deleted AND r.ledger_week IN $weeks AND r.team_id=? AND r.accepted_at>=? AND r.accepted_at<? AND $CUSTOMER_BILLING_ROW
        ORDER BY r.accepted_at DESC,r.request_id LIMIT ? OFFSET ?""",
        team, window.fromSql, window.toSql, limit, offset)
    val priced = expandBookedQuotes(mapper, auditJson, rows.map { it["sale_quote"] }, rows.map { row ->
        (row["bookedEndpoint"] as? String)?.let { endpoint -> BookedTokenRow(endpoint,row["publicModel"] as String,
            row["cacheHitTokens"] as Long,row["cacheMissTokens"] as Long,row["outputTokens"] as Long) }
    })
    return rows.mapIndexed { i,row ->
        val quote = priced[i]
        val mode = quote.get("mode")?.asString()
        val native = if (row["sourceRequestId"] == null) null else quote.path("lines").properties()
            .associate { (k,v) -> k to mapOf("quantity" to v.get("quantity"),"unit" to v.get("unit"),"amount" to v.get("amount")) }
            .takeUnless { it.isEmpty() }?.let { mapper.valueToTree<JsonNode>(it) }
        // The version reference and reconstructed purchase basis stay in Control.
        val payable = quote.get("payableRates")
        displayRates(payable)
        row - "sale_quote" - "bookedEndpoint" + mapOf("mode" to mode,"payableRates" to payable,"nativeLines" to native,
            "amountBeforeDiscount" to (quote.get("amountBeforeDiscount")?.decimalValue() ?: BigDecimal.ONE.negate()),
            "discountAmount" to (quote.get("discountAmount")?.decimalValue() ?: BigDecimal.ONE.negate()),
            "discount" to (quote.get("appliedDiscount")?.takeIf { mode != "CONTRACT_NET" }?.decimalValue() ?: BigDecimal.ONE.negate()))
    }
}
