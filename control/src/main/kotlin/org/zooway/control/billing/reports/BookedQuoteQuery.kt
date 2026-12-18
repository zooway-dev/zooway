package org.zooway.control.billing.reports

import org.zooway.control.pricing.NativeQuantity
import org.zooway.control.pricing.Rates
import org.zooway.control.pricing.Tariff
import org.zooway.control.pricing.cardRates
import org.zooway.control.pricing.forArkTier
import org.zooway.control.pricing.priceNativeLines
import org.zooway.control.pricing.priceTokenLines
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.ObjectReader
import tools.jackson.databind.exc.JsonNodeException
import tools.jackson.databind.node.ObjectNode

internal data class BookedTokenRow(val endpoint: String,val model: String,val hit: Long,val miss: Long,val output: Long)

private data class Card(val id: String, val effective: Instant, val rates: Rates)

/** One version lookup per page. Historical bookings address exact versions, including subsequently retired cards. */
internal fun JdbcTemplate.expandBookedQuotes(
    mapper: ObjectMapper,
    decimals: ObjectReader,
    values: List<Any?>,
    tokenRows: List<BookedTokenRow?>,
): List<ObjectNode> {
    val quotes = values.mapIndexed { index,value ->
        val quote = decimals.readTree(value?.toString() ?: "{}") as ObjectNode
        if (quote.remove("tokenRow")?.asBoolean(false) == true) restoreTokens(quote,requireNotNull(tokenRows[index]))
        quote
    }
    val versions = buildSet {
        for (quote in quotes) {
            version(quote)?.let(::add)
            version(quote.path("purchaseBasis"))?.let(::add)
        }
    }
    val cards = if (versions.isEmpty()) emptyMap() else query("""SELECT version_id,card_id,effective_at,
        cache_hit,cache_miss,output,cache_write,cache_write_1h,multiplier,native_rates FROM pricing_card_version
        WHERE version_id=ANY(?::uuid[])""", { r,_ -> r.getObject("version_id",UUID::class.java) to
        Card(r.getString("card_id"),r.getTimestamp("effective_at").toInstant(),r.cardRates()) },versions.toTypedArray()).toMap()
    return quotes.map { expand(mapper,it,cards) }
}

private fun restoreTokens(quote: ObjectNode,row: BookedTokenRow) {
    quote.put("unit","PER_MILLION_TOKENS").put("endpointId",row.endpoint)
    quote.putObject("quantities").put("cacheHit",row.hit).put("cacheMiss",row.miss).put("output",row.output)
    for (field in listOf("multiplier","appliedDiscount")) if (!quote.has(field)) quote.put(field,BigDecimal.ONE)
    if (quote.has("policyVersion")) {
        quote.put("publicModel",row.model)
        for (field in listOf("groupId","matchedTag","teamTermsVersion")) if (!quote.has(field)) quote.putNull(field)
        if (quote.get("endpointPriceAt")?.isBoolean == true) quote.set("endpointPriceAt",quote.get("acceptedAt"))
    }
}

private fun bookedText(value: JsonNode): String =
    if (value.isString) value.stringValue() else throw JsonNodeException.from(value, "Expected a string in the stored billing quote")

private fun version(reference: JsonNode) = reference.get("cardVersion")?.let { UUID.fromString(bookedText(it)) }

private fun rates(reference: ObjectNode, cards: Map<UUID,Card>): Rates {
    val id = version(reference)
    if (id == null) {
        check(reference.path("priceSource").asString("") == "DEFAULT_ZERO") { "Booked price has no version" }
        return Rates()
    }
    val card = checkNotNull(cards[id]) { "Missing booked price-card version $id" }
    reference.put("cardId",card.id).put("cardEffectiveAt",card.effective.toString())
    return card.rates
}

private fun expand(mapper: ObjectMapper, quote: ObjectNode, cards: Map<UUID,Card>): ObjectNode {
    if (!quote.has("appliedDiscount") || !quote.has("multiplier")) return quote
    val purchase = quote.get("purchaseBasis") as? ObjectNode
    val base = if (purchase == null) rates(quote,cards) else {
        val raw = rates(purchase,cards)
        purchase.set("rates",mapper.valueToTree(raw))
        raw.scaled(purchase.path("multiplier").decimalValue())
    }
    val discount = quote.path("appliedDiscount").decimalValue()
    val fallback = purchase != null || quote.path("mode").asString("") == "PURCHASE"
    val tariff = Tariff("",base,quote.path("multiplier").decimalValue(),emptyMap(),BigDecimal.ZERO.takeIf { fallback })
    quote.set("baseRates",mapper.valueToTree(base))
    quote.set("unitRatesBeforeDiscount",mapper.valueToTree(tariff.effectiveRates()))
    quote.set("payableRates",mapper.valueToTree(tariff.effectiveRates().scaled(discount)))
    val quantities = quote.remove("quantities") ?: return quote
    val combined = quote.remove("combinedRates")
    val booked = if (quote.path("unit").asString("") == "NATIVE") {
        val items = quantities.properties().map { (key, quantity) ->
            val keys = combined?.get(key)?.values()?.map(::bookedText) ?: listOf(key)
            NativeQuantity(key,quantity.decimalValue(),keys)
        }
        priceNativeLines(tariff,discount,items,emptyMap())
    } else {
        val tier = quote.path("serviceTier").asString("default")
        val selected = if (tier == "default") base else base.forArkTier(if (tier == "auto") "scale" else tier)
        priceTokenLines(tariff,discount,selected,quantities.properties().associate { (key,q) -> key to q.longValue() },emptyMap())
    }
    check(booked.status == "priced") { "Booked quantities cannot be valued with their referenced price card" }
    for ((key, value) in booked.detail) quote.set(key,mapper.valueToTree(value))
    return quote
}
