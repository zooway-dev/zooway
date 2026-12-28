package org.zooway.control.pricing.lookup

import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.control.catalog.CatalogLabels
import org.zooway.control.catalog.purchaseReference
import org.zooway.control.catalog.publication.AVAILABLE_ENDPOINTS
import org.zooway.control.pricing.PurchaseTarget
import org.zooway.control.pricing.Rates
import org.zooway.control.pricing.cardRates
import org.zooway.control.pricing.cutoff
import org.zooway.control.pricing.mediaLimitJson
import org.zooway.control.pricing.validAt
import java.time.Instant
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import tools.jackson.core.type.TypeReference

private val limitsByApi = object : TypeReference<Map<String, MediaPrepaidLimits>>() {}

@Component
internal class EndpointCostsQuery(private val db: JdbcTemplate) {
    data class Gap(val publicModel: String, val api: String, val missingRates: List<String>)

    private fun gaps(routes: String?, rates: Rates, target: PurchaseTarget): List<Gap> {
        if (routes == null) return emptyList()
        return mediaLimitJson.readTree(routes).properties().flatMap { (model, protocols) ->
            protocols.values().mapNotNull {
                val api = it.asString("")
                val missing = target.missing(rates, api)
                if (missing.isEmpty()) null else Gap(model, api, missing)
            }
        }
    }

    // PricingQuery treats a missing effective card as DEFAULT_ZERO; a zero-valued card still has a version.
    fun costs(id: String?, at: Instant, includeReference: Boolean = false, includeGaps: Boolean = true): List<Map<String,Any?>> {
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
                ${if (includeGaps) ",jsonb_object_agg(public_model,protocols) AS routes" else ""}
            FROM $AVAILABLE_ENDPOINTS a GROUP BY endpoint_id
        )
        SELECT e.id,s.mode,c.card_id,c.currency,p.models,pr.name,e.provider_id,nullif(e.provider_endpoint_id,'') AS wire_model,
            nullif(e.prepaid_media_limits,'{}'::jsonb) AS media_limits,
            ${if (includeGaps) "p.routes,c.cache_hit,c.cache_miss,c.output,c.cache_write,c.cache_write_1h,c.native_rates," else ""}
            ${if (includeReference) "m.metadata->'purchaseReference' AS reference_price," else ""}
            coalesce(nullif(e.upstream_model,''),nullif(m.model_code,''),e.model_id) AS upstream,
            e.protocols=ARRAY['openai-batch']::text[] AS batch_only
        FROM catalog_endpoint e CROSS JOIN moment
        LEFT JOIN (${labels.prefix}SELECT id,${labels.providerName} AS name FROM catalog_provider WHERE NOT deleted) pr ON pr.id=e.provider_id
        LEFT JOIN catalog_model m ON m.id=e.model_id AND NOT m.deleted
        LEFT JOIN bindings s ON s.endpoint_id=e.id AND s.purpose='SALE'
        LEFT JOIN bindings b ON b.endpoint_id=e.id AND b.purpose='PURCHASE'
        LEFT JOIN LATERAL (
            SELECT v.card_id,v.currency,v.cache_hit,v.cache_miss,v.output,v.cache_write,v.cache_write_1h,v.native_rates
            FROM pricing_card_version v JOIN pricing_card card ON card.id=v.card_id
            WHERE v.card_id=b.card_id AND v.effective_at<=moment.at AND ${validAt("v")} AND ${validAt("card")}
            ORDER BY v.effective_at DESC LIMIT 1
        ) c ON true
        LEFT JOIN published p ON p.endpoint_id=e.id
        WHERE ${validAt("e")} AND (?::text IS NULL OR e.id=?) ORDER BY e.id""", { row,_ ->
            val card = row.getString("card_id")
            val provider = row.getString("provider_id")
            val model = row.getString("upstream")
            val limits = row.getString("media_limits")?.let {
                // A changed supplier, model or provisioned endpoint invalidates the old media bounds.
                val current = MediaPrepaidLimits.Target(provider, model, row.getString("wire_model") ?: model)
                mediaLimitJson.readValue(it, limitsByApi).filterValues { bound -> bound.target() == current }
            }.orEmpty()
            val target = PurchaseTarget(provider, model, limits)
            val result = mutableMapOf<String,Any?>("endpointId" to row.getString("id"), "saleMode" to row.getString("mode"),
                "providerName" to row.getString("name"), "upstreamModel" to model,
                "batchOnly" to row.getBoolean("batch_only"),
                "priceSource" to (if (card == null) "DEFAULT_ZERO" else "CARD"), "cardId" to card,
                "currency" to row.getString("currency"), "publicModels" to (row.getArray("models")?.array as? Array<*>)?.toList().orEmpty())
            if (includeGaps) result["purchaseGaps"] = gaps(row.getString("routes"), if (card == null) Rates() else row.cardRates(), target)
            else result["purchaseTarget"] = target // Internal quote context only.
            if (includeReference) result["purchaseReference"] = purchaseReference(row.getString("reference_price"))
            result
        }, cutoff(at), id, id, *labels.args.toTypedArray(), id, id)
    }
}
