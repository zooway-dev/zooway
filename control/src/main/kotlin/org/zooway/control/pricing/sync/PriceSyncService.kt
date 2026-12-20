package org.zooway.control.pricing.sync

import org.zooway.common.i18n.uiText
import org.zooway.control.http.badInput
import org.zooway.control.http.outbound.PublicHttpsClient
import org.zooway.control.pricing.CardVersion
import org.zooway.control.pricing.PriceRepo
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.pricing.admin.PricingAdminManager
import org.zooway.control.pricing.PublishedCard
import org.zooway.control.pricing.Rates
import jakarta.annotation.PreDestroy
import org.springframework.core.env.Environment
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.util.concurrent.Semaphore
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

@Service
internal class PriceSyncService(env: Environment, private val cards: PriceRepo, private val bindings: PriceBindingsQuery,
                                private val publication: PriceSyncManager, admin: PricingAdminManager, pricing: PricingQuery) {
    private val checkWindow = pricing::checkPriceWindow
    private val publish = { id: String, version: CardVersion, audit: Boolean -> admin.card(id, version, checkWindow, audit) }

    private val client = PublicHttpsClient(env.getProperty("CONTROL_PRICING_SYNC_ALLOWED_ORIGINS",
        "https://openrouter.ai,https://models.dev").split(',').map(String::trim).filter(String::isNotEmpty).toSet(),
        10,env.getProperty("CONTROL_PRICING_SYNC_TEST_LOOPBACK",Boolean::class.java,false))

    // The official feed expands to several MiB and its JSON tree lives until rates have been normalized.
    // Two concurrent previews per Control bound that working set; admission never waits for another operator.
    private val previews = Semaphore(2)

    fun apply(input: PriceUpdates) = publication.apply(input.items, publish)

    fun preview(input: PricePreview): Map<String,Any?> {
        if (!previews.tryAcquire()) throw ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,uiText("sync.busy"))
        try { return quoted(input) } finally { previews.release() }
    }

    private fun quoted(input: PricePreview): Map<String,Any?> {
        if (input.purpose != null && input.purpose !in setOf("PURCHASE","SALE")) badInput(uiText("sync.purpose"))
        if (input.currency != null && !sourceCurrency(input.currency)) badInput(uiText("sync.targetCurrency"))
        input.fxRate?.let(::positive)
        val multiplier = input.multiplier?.let(::positive)
        if (input.page !in 1..301 || input.size !in 1..500 || input.targets.size > 200 ||
            input.targets.distinctBy { it.cardId }.size != input.targets.size) badInput(uiText("sync.distinct"))
        val url = when (input.source) {
            "openrouter" -> input.sourceUrl ?: "https://openrouter.ai/api/v1/models"
            "models_dev" -> input.sourceUrl ?: MODELS_DEV
            "oneapi" -> input.sourceUrl ?: badInput(uiText("sync.apiUrl"))
            else -> badInput(uiText("sync.source"))
        }
        val decoded = if (input.source == "models_dev" && url == MODELS_DEV) 16 * MIB else 4 * MIB
        val prices = SourcePrices.read(input.source,client.fetch(url,4 * MIB,decoded))
        val selected = select(prices,input)
        val current = cards.cards(input.targets.map { it.cardId })
        val hints = bindings.forModels(selected.map { it.first.modelId }.toSet(),input.purpose)
        val items = selected.map { (source,id) ->
            val card = id?.let { current[it] ?: badInput(uiText("sync.missing")) }
            if (card != null && input.currency != null && input.currency != card.currency)
                badInput(uiText("sync.previewCurrency"))
            val currency = input.currency ?: card?.currency ?: "USD"
            val fx = input.fxRate ?: if (currency == "USD") BigDecimal.ONE else badInput(uiText("sync.rateRequired"))
            if (currency == "USD" && fx.compareTo(BigDecimal.ONE) != 0) badInput(uiText("sync.usd"))
            compare(source,id,card,currency,fx,multiplier ?: card?.multiplier ?: BigDecimal.ONE,hints[source.modelId].orEmpty())
        }
        return mapOf("source" to input.source,"sourceCurrency" to "USD","unit" to "PER_MILLION_TOKENS",
            "total" to if (input.targets.isEmpty()) prices.size else input.targets.size,
            "page" to input.page,"size" to input.size,"items" to items)
    }

    private fun select(prices: List<SourcePrice>,input: PricePreview): List<Pair<SourcePrice,String?>> {
        if (input.targets.isEmpty()) return prices.drop((input.page-1)*input.size).take(input.size).map { it to null }
        if (input.page != 1) badInput(uiText("sync.page"))
        val byId = prices.associateBy { it.provider to it.modelId }
        return input.targets.map { target ->
            val row = byId[target.provider to target.modelId] ?: badInput(uiText("sync.model"))
            row to target.cardId
        }
    }

    private fun compare(source: SourcePrice,id: String?,card: PublishedCard?,currency: String,fx: BigDecimal,
                        multiplier: BigDecimal,candidates: List<BoundCard>): Map<String,Any?> {
        val rates = source.rates?.scaled(fx)
        val reason = when {
            source.reason.isNotEmpty() -> source.reason
            rates != null && card != null && changesUnmappedRate(card,rates,multiplier) ->
                uiText("sync.multiplier")
            rates != null && rates.textRates().any { !validAmount(it) } -> uiText("sync.precision")
            else -> ""
        }
        val converted = rates?.takeIf { reason.isEmpty() }
        val directions = directions(converted,card,multiplier)
        val type = when {
            reason.isNotEmpty() -> "manual_review"
            card == null -> "added"
            "increased" in directions.values && "decreased" in directions.values -> "mixed"
            "increased" in directions.values -> "increased"
            "decreased" in directions.values -> "decreased"
            "added" in directions.values -> "added"
            else -> "unchanged"
        }
        val current = card?.let { mapOf("versionId" to it.versionId,"currency" to it.currency,
            "multiplier" to plain(it.multiplier), "rates" to strings(it.rates), "native" to it.rates.native.mapValues { p -> plain(p.value) }) }
        val proposed = if (converted != null && card != null) strings(converted).filterValues { it != null } +
            mapOf("cardId" to id,"currency" to currency,"multiplier" to plain(multiplier),"expectedVersionId" to card.versionId) else null
        return mapOf("provider" to source.provider,"modelId" to source.modelId,"cardId" to id,"currency" to currency,
            "fxRate" to plain(fx),"multiplier" to plain(multiplier),"upstream" to source.rates?.let(::strings),
            "current" to current,"converted" to converted?.let(::strings),"fieldChanges" to directions,"changeType" to type,
            "reason" to reason,"candidateBindings" to candidates,"applyItem" to proposed,
            "nativeMultiplierChanged" to (card != null && card.rates.native.isNotEmpty() && multiplier.compareTo(card.multiplier) != 0))
    }

    private fun strings(rates: Rates) = rates.tokenFields().mapValues { (_,value) -> value?.let(::plain) }
    private fun directions(rates: Rates?,current: PublishedCard?,multiplier: BigDecimal): Map<String,String> {
        if (rates == null) return emptyMap()
        val old = current?.rates?.tokenFields().orEmpty()
        return rates.tokenFields().mapValues { (key,value) ->
            val before = old[key]?.multiply(current!!.multiplier)
            val after = (value ?: old[key])?.multiply(multiplier)
            when {
                after == null -> "unknown"
                before == null -> "added"
                after > before -> "increased"
                after < before -> "decreased"
                else -> "unchanged"
            }
        }
    }

    @PreDestroy fun close() = client.close()

    companion object {
        private const val MODELS_DEV = "https://models.dev/api.json"
        private const val MIB = 1024 * 1024
    }
}
