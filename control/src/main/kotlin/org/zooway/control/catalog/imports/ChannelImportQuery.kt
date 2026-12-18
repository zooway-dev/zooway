package org.zooway.control.catalog.imports

import org.zooway.control.pricing.Rates
import org.zooway.control.pricing.cardRates
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

/** The import reads through the current write transaction so new providers are visible to later rows. */
@Component
internal class ChannelImportQuery(private val db: JdbcTemplate) {
    fun providerExists(id: String): Boolean = db.queryForObject(
        "SELECT EXISTS(SELECT FROM catalog_provider WHERE id=?)", Boolean::class.java, id) == true

    fun endpointExists(id: String): Boolean = db.queryForObject(
        "SELECT EXISTS(SELECT FROM catalog_endpoint WHERE id=?)", Boolean::class.java, id) == true

    fun activeProvider(id: String): Boolean = db.queryForObject(
        "SELECT EXISTS(SELECT FROM catalog_provider WHERE id=? AND NOT deleted)", Boolean::class.java, id) == true

    fun activeModel(id: String): Boolean = db.queryForObject(
        "SELECT EXISTS(SELECT FROM catalog_model WHERE id=? AND NOT deleted)", Boolean::class.java, id) == true

    fun activeCard(id: String): Rates? = db.query("""SELECT v.* FROM pricing_card c JOIN pricing_card_version v ON v.card_id=c.id
        WHERE c.id=? AND NOT c.deleted AND NOT v.deleted AND v.effective_at<=clock_timestamp()
        ORDER BY v.effective_at DESC LIMIT 1""", { row, _ -> row.cardRates() }, id).singleOrNull()
}
