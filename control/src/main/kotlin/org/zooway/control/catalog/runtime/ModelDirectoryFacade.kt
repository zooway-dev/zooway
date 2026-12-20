package org.zooway.control.catalog.runtime

import org.zooway.control.catalog.catalogId
import org.zooway.control.catalog.publication.ModelFilter
import org.zooway.control.http.missing
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.pricing.Rates
import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class ModelDirectoryFacade(private val query: ModelDirectoryQuery, private val pricing: PricingQuery) {
    fun list(user: UUID?, teamId: UUID?, filter: ModelFilter): Map<String, Any?> = query.consistent {
        val visible = visible(user, teamId, byPublication = filter.byPublication)
        val scope = narrow(visible, filter)
        val total = count(scope)
        val offset = filter.page.toLong() * filter.size
        val items = when {
            offset >= total -> emptyList()
            filter.sort == "price_asc" -> priced(cards(scope, teamId, null, 0, filter.sort), teamId)
                .sortedWith(priceOrder).drop(offset.toInt()).take(filter.size)
            else -> priced(cards(scope, teamId, filter.size, offset, filter.sort), teamId)
        }
        mapOf("page" to filter.page, "size" to filter.size, "total" to total,
            "items" to items, "facets" to facets(visible, filter))
    }

    fun detail(user: UUID?, teamId: UUID?, publicModel: String): Map<String, Any?> = query.consistent {
        val scope = visible(user, teamId, catalogId(publicModel))
        priced(cards(scope, teamId, 1, 0), teamId)
    }.singleOrNull() ?: missing()

    private fun priced(cards: ModelDirectoryQuery.Cards?, team: UUID?): List<Map<String, Any?>> {
        if (cards == null) return emptyList()
        return cards.rows.map { row ->
            val id = row.getValue("publicModel") as String
            val mode = row.getValue("guestMode") as String
            fun quote(candidates: List<String>) = when {
                team != null -> pricing.teamQuote(team, id, candidates, cards.quotedAt)
                mode != "NONE" -> pricing.guestQuote(id, candidates, mode, cards.quotedAt)
                else -> null
            }
            // Fixed contracts can quote an empty list. Only quote Batch after eligibility has been established.
            val batchPrice = cards.batchEndpoints[id]?.let(::quote)?.takeIf { !(it["prices"] as? List<*>).isNullOrEmpty() }
            val price = if (row["protocols"] == listOf("openai-batch")) batchPrice else quote(cards.onlineEndpoints[id].orEmpty())
            val names = row.getValue("names") as List<*>
            val visibility = row.getValue("visibility") as List<*>
            val aliases = names.mapIndexedNotNull { i, name ->
                if (name == id) null else mapOf("publicModel" to name, "guestVisible" to visibility[i])
            }
            (row - listOf("vendorId", "vendorName", "vendorLogo", "guestMode", "names", "visibility")) + mapOf(
                "aliases" to aliases,
                "priceHidden" to (team == null && mode == "NONE"),
                "vendor" to mapOf("id" to row["vendorId"], "name" to row["vendorName"], "logoUrl" to row["vendorLogo"]),
                "protocolSupport" to cards.protocolSupport[id].orEmpty(), "price" to price, "batchPrice" to batchPrice)
        }
    }

    // Sort the same payable quote that the viewer sees. Different currencies and native units stay in separate groups.
    private fun priceKey(row: Map<String, Any?>): Triple<String, String, java.math.BigDecimal>? {
        val entries = (row["price"] as? Map<*, *>)?.get("prices") as? List<*> ?: return null
        for (entry in entries.filterIsInstance<Map<*, *>>()) {
            val data = entry["payableRates"] ?: entry["rates"]
            val rates = (if (data is Map<*, *>) data["min"] else data) as? Rates ?: continue
            val native = rates.native.minByOrNull { it.key }
            val tokenRate = rates.cacheMiss?.takeIf { it.signum() >= 0 } ?: rates.output?.takeIf { it.signum() >= 0 }
            if (tokenRate != null) return Triple(entry["currency"].toString(), "tokens", tokenRate)
            if (native != null) return Triple(entry["currency"].toString(), native.key, native.value)
        }
        return null
    }

    private val priceOrder = compareBy<Map<String, Any?>>({ priceKey(it) == null }, { priceKey(it)?.first },
        { priceKey(it)?.second }, { priceKey(it)?.third }, { it["publicModel"] as String })
}
