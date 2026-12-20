package org.zooway.control.billing.reports

import org.zooway.control.http.HistoryWindow
import org.zooway.control.http.badInput
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.ObjectReader
import tools.jackson.databind.node.ObjectNode

// The original request stays available for wallet reconciliation after its native bill takes over the sale.
internal const val CUSTOMER_BILLING_ROW = "r.hold_native_billing_id=''"

// Both the team bill and an individual receipt show only the attempt delivered to the customer.
internal const val DELIVERED_ATTEMPT = """a.ledger_week=r.ledger_week AND a.request_id=r.request_id
    AND a.attempt_id=r.delivered_attempt_id AND NOT a.deleted"""
internal const val DELIVERED_TOKENS = """
    coalesce(a.cache_hit,-1) AS "cacheHitTokens",coalesce(a.cache_miss,-1) AS "cacheMissTokens",
    coalesce(a.cache_write,-1) AS "cacheWriteTokens",coalesce(a.output_tokens,-1) AS "outputTokens"
"""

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
