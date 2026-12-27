package org.zooway.control.pricing

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.JsonNode
import tools.jackson.databind.exc.JsonNodeException
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

internal data class Rates(val cacheHit: BigDecimal? = null, val cacheMiss: BigDecimal? = null,
                          val output: BigDecimal? = null, val cacheWrite: BigDecimal? = null, val cacheWrite1h: BigDecimal? = null,
                          @get:JsonInclude(JsonInclude.Include.NON_EMPTY) @param:JsonSetter(contentNulls = Nulls.FAIL)
                          val native: Map<String, BigDecimal> = emptyMap()) {
    fun textRates() = listOfNotNull(cacheHit, cacheMiss, output, cacheWrite, cacheWrite1h)

    fun forDisplay() = copy(cacheHit = cacheHit ?: unsetRate, cacheMiss = cacheMiss ?: unsetRate,
        output = output ?: unsetRate, cacheWrite = cacheWrite ?: unsetRate, cacheWrite1h = cacheWrite1h ?: unsetRate)

    fun scaled(factor: BigDecimal) = Rates(cacheHit?.multiply(factor), cacheMiss?.multiply(factor),
        output?.multiply(factor), cacheWrite?.multiply(factor), cacheWrite1h?.multiply(factor),
        native.mapValues { (_, rate) -> rate.multiply(factor) })
}

private val unsetRate = BigDecimal.ONE.negate()
private val ratesJson = JsonMapper.builder().build()
private val nativeRatesType = object : TypeReference<Map<String, BigDecimal>>() {}

internal fun Rates.nativeJson(): String = ratesJson.writeValueAsString(
    native.filterValues { it.signum() >= 0 }.mapValues { (_, rate) -> rate.stripTrailingZeros() })

internal fun Rates.forArkTier(tier: String) = Rates(native["$tier.cacheHit"], native["$tier.cacheMiss"], native["$tier.output"],
    native["$tier.cacheWrite"], native["$tier.cacheWrite1h"])

internal fun ResultSet.cardRates(): Rates {
    fun rate(column: String) = getBigDecimal(column).takeIf { it.signum() >= 0 }
    return Rates(rate("cache_hit"), rate("cache_miss"), rate("output"), rate("cache_write"), rate("cache_write_1h"),
        ratesJson.readValue(getString("native_rates"), nativeRatesType))
}

internal data class CardVersion(val currency: String, val rates: Rates, val multiplier: BigDecimal = BigDecimal.ONE,
                                val effectiveAt: Instant? = null)
internal data class EndpointVersion(val mode: String = "CARD", val cardId: String? = null, val currency: String? = null,
                                   val multiplier: BigDecimal = BigDecimal.ONE, val effectiveAt: Instant? = null)
internal data class QuoteRule(val id: String, val mode: String, val cardId: String? = null,
                             val groupId: String? = null, val tag: String? = null) {
    fun matches(terms: TeamTerms) = when {
        groupId != null -> groupId == terms.groupId
        tag != null -> tag in terms.tags
        else -> true
    }
}

internal fun List<QuoteRule>.storedRules(): String = ratesJson.writeValueAsString(map { it.fields() })

internal fun QuoteRule.fields(): Map<String, String> = mapOf("rule_id" to id, "mode" to mode,
    "card_id" to cardId.orEmpty(), "group_id" to groupId.orEmpty(), "tag" to tag.orEmpty())

internal fun ResultSet.quoteRules(): List<QuoteRule> = ratesJson.readTree(getString("rules")).values().map { item ->
    fun field(name: String): String {
        val value = item.get(name)
        if (value.isString) return value.stringValue()
        // Stored selectors encode an absent optional value as the empty string, never JSON null.
        if (value.isNull) throw NullPointerException("Null stored pricing rule field: $name")
        throw JsonNodeException.from(value, "Expected a string in the stored pricing rule: $name")
    }
    QuoteRule(field("rule_id"), field("mode"), field("card_id").ifEmpty { null },
        field("group_id").ifEmpty { null }, field("tag").ifEmpty { null })
}

internal data class PolicyVersion(val rules: List<QuoteRule>, val guestMode: String = "NONE",
                                 val guestCardId: String? = null, val effectiveAt: Instant? = null,
                                 val undeliveredPolicy: String = "WAIVE")
internal data class GroupVersion(val discount: BigDecimal = BigDecimal.ONE, val effectiveAt: Instant? = null)
internal data class TeamVersion(val groupId: String? = null, val tags: Set<String> = emptySet(), val effectiveAt: Instant? = null)
internal data class DiagnosticVersion(val teamId: UUID, val cardId: String, val expectedTermsVersionId: UUID? = null)
internal data class TeamTerms(val groupId: String? = null, val tags: Set<String> = emptySet(), val versionId: UUID? = null,
                              val internalUse: Boolean = false, val diagnosticTeamId: UUID? = null)
internal data class VersionStamp(val versionId: UUID, val effectiveAt: Instant)
internal fun cutoff(at: Instant): Timestamp = Timestamp.from(at.truncatedTo(ChronoUnit.MICROS))
internal data class Charge(val status: String, val currency: String? = null, val amount: BigDecimal? = null,
                           val detail: Map<String, Any?> = emptyMap())

internal data class Tariff(val currency: String, val rates: Rates, val multiplier: BigDecimal, val versions: Map<String, Any?>,
                           val defaultUnitPrice: BigDecimal? = null) {
    fun effectiveRates() = rates.scaled(multiplier)
}

internal fun missingPrice(reason: String, detail: Map<String, Any?> = emptyMap()) =
    Charge("missing_price", null, null, detail + ("reason" to reason))

private data class VerifiedCounts(val hit: Long, val miss: Long, val output: Long, val write: Long?, val write1h: Long?, val searches: Long?)
private data class Evidence(val status: String, val counts: VerifiedCounts? = null)

private fun evidence(node: JsonNode?): Evidence {
    val reported = node?.get("status")?.takeIf { it.isString }?.stringValue() ?: return Evidence("unknown")
    var invalid = false
    fun count(key: String): Long? {
        val raw = node.get(key)?.takeUnless { it.isNull } ?: return null
        if (raw.isIntegralNumber && raw.canConvertToLong() && raw.longValue() >= 0) return raw.longValue()
        invalid = true
        return null
    }
    val input = count("inputTokens")
    val hit = count("cacheHitTokens")
    val miss = count("cacheMissTokens")
    val output = count("outputTokens")
    val total = count("totalTokens")
    val write = count("cacheWriteTokens")
    val write1h = count("cacheWrite1hTokens")
    val searches = count("searchCalls")
    // Compare by subtraction so Long.MAX_VALUE remains a valid reported quantity.
    val inputConflict = input != null && hit != null && miss != null && (hit > input || input - hit != miss)
    val totalConflict = input != null && output != null && total != null && (output > total || total - output != input)
    val writeConflict = (write != null && miss != null && write > miss) ||
        (write1h != null && ((write != null && write1h > write) || (miss != null && write1h > miss)))
    if (invalid || reported == "inconsistent" || inputConflict || totalConflict || writeConflict) {
        return Evidence("inconsistent")
    }
    if (reported == "incomplete") return Evidence("incomplete")
    if (reported != "consistent") return Evidence("unknown")
    if (input == null && hit == null && miss == null && output == null && total == null && write == null) return Evidence("unknown")
    if (input == null || hit == null || miss == null || output == null || total == null) return Evidence("incomplete")
    return Evidence("consistent", VerifiedCounts(hit, miss, output, write, write1h, searches))
}

internal fun tokenUsageStatus(counts: JsonNode?): String = evidence(counts).status

/** The returned detail retains the rates and quantities before any invoice-level rounding. */
internal fun priceUsage(tariff: Tariff, discount: BigDecimal, reconciliation: JsonNode?, context: Map<String, Any?>): Charge {
    val tier = if (reconciliation?.path("providerId")?.asString("") == "volcengine-ark-beijing")
        reconciliation.get("serviceTier")?.asString("") else null
    val detail = context + tariff.versions + (tier?.let { mapOf("serviceTier" to it) } ?: emptyMap()) +
        mapOf("unit" to "PER_MILLION_TOKENS", "baseRates" to tariff.rates,
        "multiplier" to tariff.multiplier, "appliedDiscount" to discount,
        "unitRatesBeforeDiscount" to tariff.effectiveRates(), "payableRates" to tariff.effectiveRates().scaled(discount))
    fun unconfirmed(reason: String) = Charge("missing_usage", tariff.currency, null, detail + ("reason" to reason))
    val observed = evidence(reconciliation)
    val (hit, miss, output, write, write1h, searches) = observed.counts ?: return unconfirmed(observed.status)
    val ark = reconciliation?.path("providerId")?.asString("") == "volcengine-ark-beijing"
    val requested = reconciliation?.get("requestedServiceTier")?.asString("")
    if (ark && tier == null && requested != null && requested != "default") return unconfirmed("missing_service_tier")
    val rates = when (tier) {
        null, "default" -> tariff.rates
        "flex", "fast", "scale", "auto" -> {
            val prefix = if (tier == "auto") "scale" else tier
            tariff.rates.forArkTier(prefix)
        }
        else -> return unconfirmed("unknown_service_tier")
    }
    if (miss > 0 && rates.cacheWrite != null && write == null && (rates.cacheMiss == null || rates.cacheWrite.compareTo(rates.cacheMiss) != 0)) {
        return unconfirmed("missing_cache_write")
    }
    val ordinaryWritePrice = rates.cacheWrite ?: rates.cacheMiss
    if (rates.cacheWrite1h != null && write1h == null && miss > 0 && write != 0L &&
        (ordinaryWritePrice == null || rates.cacheWrite1h.compareTo(ordinaryWritePrice) != 0)) return unconfirmed("missing_cache_write_1h")
    val billed1h = write1h?.takeIf { rates.cacheWrite1h != null } ?: 0L
    val billedWrite = write?.takeIf { rates.cacheWrite != null }?.minus(billed1h)
    val buckets = linkedMapOf("cacheHit" to hit, "cacheMiss" to (miss - billed1h - (billedWrite ?: 0L)), "output" to output)
    if (billedWrite != null) buckets["cacheWrite"] = billedWrite
    if (rates.cacheWrite1h != null && write1h != null) buckets["cacheWrite1h"] = billed1h
    if (searches != null) buckets["searchCall"] = searches
    return priceTokenLines(tariff,discount,rates,buckets,detail)
}

internal fun priceTokenLines(tariff: Tariff, discount: BigDecimal, rates: Rates, quantities: Map<String,Long>,
                             detail: Map<String,Any?>): Charge {
    val lines = mutableMapOf<String, Any?>()
    var baseAmount = BigDecimal.ZERO
    for ((key, quantity) in quantities) {
        val rate = when (key) {
            "cacheHit" -> rates.cacheHit
            "cacheMiss" -> rates.cacheMiss
            "cacheWrite" -> rates.cacheWrite
            "cacheWrite1h" -> rates.cacheWrite1h
            "output" -> rates.output
            "searchCall" -> rates.native[key]
            else -> error("Unknown booked token unit $key")
        }
        val unitPrice = rate ?: tariff.defaultUnitPrice
        if (unitPrice == null && quantity > 0) return Charge("missing_price", tariff.currency, null, detail + ("reason" to "missing_rate_$key"))
        val product = (unitPrice ?: BigDecimal.ZERO).multiply(BigDecimal.valueOf(quantity))
        val base = if (key == "searchCall") product else product.movePointLeft(6)
        val beforeDiscount = base.multiply(tariff.multiplier)
        baseAmount += base
        val line = mutableMapOf<String, Any?>("baseRate" to unitPrice, "defaulted" to (rate == null && tariff.defaultUnitPrice != null),
            "baseAmount" to base, "amountBeforeDiscount" to beforeDiscount, "amount" to beforeDiscount.multiply(discount))
        if (key == "searchCall") {
            line["quantity"] = quantity
            line["unit"] = nativeRateUnit(key)
        } else line["tokens"] = quantity
        lines[key] = line
    }
    val beforeDiscount = baseAmount.multiply(tariff.multiplier)
    val amount = beforeDiscount.multiply(discount)
    val units = if ("searchCall" in quantities) detail + ("unit" to "MIXED") else detail
    return Charge("priced", tariff.currency, amount, units + mapOf("lines" to lines, "baseAmount" to baseAmount,
        "amountBeforeDiscount" to beforeDiscount, "discountAmount" to beforeDiscount - amount))
}
