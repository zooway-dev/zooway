package org.zooway.control.pricing.lookup

import org.zooway.control.catalog.CatalogLabels
import org.zooway.control.catalog.purchaseReference
import org.zooway.control.catalog.publication.AVAILABLE_ENDPOINTS
import org.zooway.control.pricing.cutoff
import org.zooway.control.pricing.validAt
import java.time.Instant
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

@Component
internal class EndpointCostsQuery(private val db: JdbcTemplate) {
    // PricingQuery treats a missing effective card as DEFAULT_ZERO; a zero-valued card still has a version.
    fun costs(id: String?, at: Instant, includeReference: Boolean = false): List<Map<String,Any?>> {
        val labels = CatalogLabels()
        return db.query("""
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
        SELECT e.id,s.mode,c.card_id,c.currency,p.models,pr.name,
            ${if (includeReference) "m.metadata->'purchaseReference' AS reference_price," else ""}
            coalesce(nullif(e.upstream_model,''),nullif(m.model_code,''),e.model_id) AS upstream,
            e.protocols=ARRAY['openai-batch']::text[] AS batch_only
        FROM catalog_endpoint e CROSS JOIN moment
        LEFT JOIN (${labels.prefix}SELECT id,${labels.providerName} AS name FROM catalog_provider WHERE NOT deleted) pr ON pr.id=e.provider_id
        LEFT JOIN catalog_model m ON m.id=e.model_id AND NOT m.deleted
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
            val result = mapOf("endpointId" to row.getString("id"), "saleMode" to row.getString("mode"),
                "providerName" to row.getString("name"), "upstreamModel" to row.getString("upstream"),
                "batchOnly" to row.getBoolean("batch_only"),
                "priceSource" to (if (card == null) "DEFAULT_ZERO" else "CARD"), "cardId" to card,
                "currency" to row.getString("currency"), "publicModels" to (row.getArray("models")?.array as? Array<*>)?.toList().orEmpty())
            if (includeReference) result + ("purchaseReference" to purchaseReference(row.getString("reference_price"))) else result
        }, cutoff(at), id, id, *labels.args.toTypedArray(), id, id)
    }
}
