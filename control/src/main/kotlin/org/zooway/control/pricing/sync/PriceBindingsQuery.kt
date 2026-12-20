package org.zooway.control.pricing.sync

import org.zooway.common.i18n.uiText
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

internal data class BoundCard(val modelId: String,val endpointId: String,val providerId: String,val purpose: String,val cardId: String)

@Component
internal class PriceBindingsQuery(private val db: JdbcTemplate) {
    fun forModels(models: Set<String>, purpose: String?): Map<String,List<BoundCard>> {
        if (models.isEmpty()) return emptyMap()
        val rows = db.query("""SELECT coalesce(nullif(e.upstream_model,''),m.model_code),e.id,e.provider_id,b.purpose,b.card_id
            FROM catalog_endpoint e JOIN catalog_model m ON m.id=e.model_id AND NOT m.deleted
            JOIN LATERAL (SELECT DISTINCT ON (v.purpose) v.purpose,v.card_id,v.mode FROM pricing_endpoint_version v
                WHERE v.endpoint_id=e.id AND NOT v.deleted AND v.effective_at<=statement_timestamp()
                ORDER BY v.purpose,v.effective_at DESC) b ON b.mode='CARD'
            WHERE NOT e.deleted AND coalesce(nullif(e.upstream_model,''),m.model_code)=ANY(?::text[])
                AND (?::text IS NULL OR b.purpose=?) ORDER BY e.id,b.purpose LIMIT 2001""", { row,_ ->
            BoundCard(row.getString(1),row.getString(2),row.getString(3),row.getString(4),row.getString(5))
        },models.toTypedArray(),purpose,purpose)
        if (rows.size > 2000) org.zooway.control.http.badInput(uiText("pricing.targets"))
        return rows.groupBy { it.modelId }
    }
}
