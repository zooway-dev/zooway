package org.zooway.control.pricing.sync

import org.zooway.common.i18n.uiText
import org.zooway.control.http.badInput
import org.zooway.control.pricing.PublishedCard
import org.zooway.control.pricing.Rates
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

internal data class PriceTarget(val modelId: String, val cardId: String, val provider: String = "")
internal data class PricePreview(val source: String, val sourceUrl: String? = null, val currency: String? = null,
    val fxRate: BigDecimal? = null, val multiplier: BigDecimal? = null, val purpose: String? = null,
    val targets: List<PriceTarget> = emptyList(),val page: Int = 1,val size: Int = 200)
internal data class PriceUpdate(val cardId: String, val currency: String, val cacheHit: BigDecimal? = null,
    val cacheMiss: BigDecimal? = null, val output: BigDecimal? = null, val cacheWrite: BigDecimal? = null,
    val cacheWrite1h: BigDecimal? = null, val multiplier: BigDecimal? = null,
    val expectedVersionId: UUID? = null, val effectiveAt: Instant? = null) {
    fun merged(previous: Rates) = Rates(cacheHit ?: previous.cacheHit, cacheMiss ?: previous.cacheMiss,
        output ?: previous.output, cacheWrite ?: previous.cacheWrite, cacheWrite1h ?: previous.cacheWrite1h, previous.native)
}
internal data class PriceUpdates(val items: List<PriceUpdate>)

internal fun validAmount(value: BigDecimal): Boolean {
    val n = value.stripTrailingZeros()
    return n.signum() >= 0 && n.scale() <= 18 && n.precision().toLong() - n.scale() <= 24
}
internal fun positive(value: BigDecimal): BigDecimal {
    if (value.signum() <= 0 || !validAmount(value)) badInput(uiText("sync.rate"))
    return value
}
internal fun Rates.tokenFields() = linkedMapOf("cacheMiss" to cacheMiss, "output" to output,
    "cacheHit" to cacheHit, "cacheWrite" to cacheWrite, "cacheWrite1h" to cacheWrite1h)
internal fun changesUnmappedRate(current: PublishedCard, quoted: Rates, multiplier: BigDecimal): Boolean {
    if (current.multiplier.compareTo(multiplier) == 0) return false
    if (current.rates.native.values.any { it.signum() > 0 }) return true
    val quotedFields = quoted.tokenFields()
    return current.rates.tokenFields().any { (key,price) -> price != null && price.signum() > 0 && quotedFields[key] == null }
}
internal fun plain(value: BigDecimal): String = value.stripTrailingZeros().toPlainString()
internal fun sourceCurrency(value: String) = value.length == 3 && value.all { it in 'A'..'Z' }
