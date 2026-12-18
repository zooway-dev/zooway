package org.zooway.control.pricing.lookup

import org.zooway.control.catalog.publication.AVAILABLE_ENDPOINTS
import org.zooway.control.pricing.cutoff
import org.zooway.control.pricing.validAt
import java.time.Instant
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

@Component
internal class EndpointCostsQuery(private val db: JdbcTemplate) {
    // PricingQuery treats a missing effective card as DEFAULT_ZERO; a zero-valued card still has a version.
    fun costs(id: String?, at: Instant): List<Map<String,Any?>> = db.query("""
        WITH moment AS (SELECT ?::timestamptz AS at),
        bindings AS (
            SELECT DISTINCT ON (v.endpoint_id,v.purpose) v.endpoint_id,v.purpose,v.mode,v.card_id
            FROM pricing_endpoint_version v CROSS JOIN moment
            WHERE v.effective_at<=moment.at AND ${validAt("v")} AND (?::text IS NULL OR v.endpoint_id=?)
            ORDER BY v.endpoint_id,v.purpose,v.effective_at DESC
        ), published AS (
            SELECT endpoint_id,array_agg(public_model ORDER BY public_model) AS models
            FROM $AVAILABLE_ENDPOINTS a GROUP BY endpoint_id
        )
        SELECT e.id,s.mode,c.card_id,c.currency,p.models
        FROM catalog_endpoint e CROSS JOIN moment
        LEFT JOIN bindings s ON s.endpoint_id=e.id AND s.purpose='SALE'
        LEFT JOIN bindings b ON b.endpoint_id=e.id AND b.purpose='PURCHASE'
        LEFT JOIN LATERAL (
            SELECT v.card_id,v.currency FROM pricing_card_version v JOIN pricing_card card ON card.id=v.card_id
            WHERE v.card_id=b.card_id AND v.effective_at<=moment.at AND ${validAt("v")} AND ${validAt("card")}
            ORDER BY v.effective_at DESC LIMIT 1
        ) c ON true
        LEFT JOIN published p ON p.endpoint_id=e.id
        WHERE ${validAt("e")} AND (?::text IS NULL OR e.id=?) ORDER BY e.id""", { row,_ ->
        val card = row.getString("card_id")
        mapOf("endpointId" to row.getString("id"), "saleMode" to row.getString("mode"),
            "priceSource" to (if (card == null) "DEFAULT_ZERO" else "CARD"), "cardId" to card,
            "currency" to row.getString("currency"), "publicModels" to (row.getArray("models")?.array as? Array<*>)?.toList().orEmpty())
    }, cutoff(at), id, id, id, id)
}
