package org.zooway.control.diagnostics

import org.zooway.common.i18n.uiText
import org.zooway.common.delegation.PROBE_OUTPUT_TOKENS
import org.zooway.common.delegation.ProbeEstimate
import org.zooway.common.delegation.ProbeLimits
import org.zooway.common.media.MediaApi
import org.zooway.control.billing.wallet.WalletQuery
import org.zooway.control.billing.wallet.WalletView
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import org.zooway.control.pricing.PrepaidEndpoint
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.pricing.Tariff
import org.zooway.control.pricing.prepaidChatApis
import org.zooway.control.pricing.prepaidTextAmount
import org.zooway.control.pricing.preview.SampleUsage
import org.zooway.control.pricing.priceNativeUsage
import org.zooway.control.pricing.priceUsage
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException

@Component
internal class EndpointProbeFacade(private val endpoints: EndpointProbeQuery, private val wallets: WalletQuery,
                                    private val prices: PricingQuery) {
    fun trial(id: String, revision: Long) = endpoints.snapshot {
        endpoints.trial(id, revision, prices.textPurchaseConfigured(id, Instant.now()))
    }

    fun limits(id: String, input: ProbeEstimate): ProbeLimits {
        val target = endpoints.target(id, input)
        if (!target.needsHold) return ProbeLimits()
        return try {
            val quote = prices.prepaidMediaQuote(target.teamId, input.publicModel, input.protocol, listOf(id), Instant.now())
            ProbeLimits(quote.limits)
        } catch (e: ResponseStatusException) {
            if (e.statusCode != HttpStatus.SERVICE_UNAVAILABLE) throw e
            ProbeLimits(blocked = uiText("probe.prepaid"))
        }
    }

    // The diagnostic payer and the exact publication come from the same snapshot as both tariffs.
    // An ungranted alias can already have a valid contract. Never substitute the guest or a customer's rate.
    private fun rates(target: ProbeEndpoint, id: String, model: String): PricingQuery.PreviewRates {
        val at = Instant.now()
        return prices.previewRates(prices.membership(target.teamId, at), model, setOf(id), at)
    }

    private fun ProbeEndpoint.details(id: String, sample: ProbeEstimate) = mapOf(
        "endpointId" to id, "protocol" to sample.protocol, "publicModel" to sample.publicModel,
        "modelId" to modelId, "providerId" to provider, "providerModel" to model, "catalogRevision" to revision.toString(),
        "teamId" to teamId.toString(), "teamName" to teamName)

    // This is a necessary single-request hold, not a charge or a reservation for the whole run.
    // Until specs are known a one-token sample can distinguish a free card from a missing rate.
    private fun ProbeEndpoint.textHold(id: String, sale: Tariff?, discount: BigDecimal?): BigDecimal? {
        if (!needsHold || sale == null || discount == null) return null
        val limits = PrepaidEndpoint(id, provider, contextWindow.coerceAtLeast(1), maxOutput.coerceAtLeast(1))
        return try {
            prepaidTextAmount(sale.copy(defaultUnitPrice = null), discount, limits,
                minOf(limits.maxOutputTokens, PROBE_OUTPUT_TOKENS.toLong()))
        } catch (e: ResponseStatusException) {
            if (e.statusCode != HttpStatus.SERVICE_UNAVAILABLE) throw e
            null
        }
    }

    private fun WalletView.covers(hold: BigDecimal?): Boolean {
        val remaining = when {
            prepaid -> available
            creditLimit != null && creditUsed != null -> creditLimit - creditUsed
            else -> null
        } ?: return false
        return if (hold == null) remaining.signum() > 0 else remaining >= hold
    }

    fun readiness(user: UUID, id: String, protocol: String, publicModel: String): Map<String, Any?> = endpoints.snapshot {
        if (protocol !in prepaidChatApis) badInput(uiText("probe.unsupported"))
        val sample = ProbeEstimate(protocol, publicModel)
        val target = endpoints.target(id, sample)
        val wallet = wallets.view(target.teamId)
        val currency = if (wallet.prepaid) wallet.currency else wallet.creditCurrency
        val rates = rates(target, id, publicModel)
        val purchase = rates.purchases[id]
        val sale = rates.sales[id]
        val discount = rates.discount
        val text = SampleUsage()
        val purchaseReady = text.estimate(purchase, BigDecimal.ONE, protocol).ready
        val saleRates = text.estimate(sale, discount, protocol).ready
        val hold = target.textHold(id, sale, discount)
        val saleReady = saleRates && (!target.needsHold || hold != null && currency != null && currency == sale?.currency)
        val fundsAvailable = !target.needsHold || wallet.covers(hold.takeIf { saleReady })
        target.details(id, sample) + endpoints.access(user, target.teamId, publicModel) + mapOf(
            "billingMode" to wallet.billingMode, "needsHold" to target.needsHold, "currency" to currency,
            "visionHold" to hold?.takeIf { target.specsReady && saleReady }?.toPlainString(),
            "fundsAvailable" to fundsAvailable, "specsReady" to target.specsReady,
            "priceSource" to (if (purchase?.versions?.get("cardId") == null) "DEFAULT_ZERO" else "CARD"),
            "purchaseReady" to purchaseReady, "saleReady" to saleReady, "saleRuleMatched" to (rates.rule != null))
    }

    fun estimate(id: String, sample: ProbeEstimate): Map<String, Any?> = endpoints.snapshot {
        val target = endpoints.target(id, sample)
        if (target.revision != sample.catalogRevision) conflict(uiText("probe.refresh"))
        val rates = rates(target, id, sample.publicModel)
        val cost = rates.purchases[id]?.takeIf { it.versions["cardId"] != null }
        val sale = rates.sales[id]
        val media = MediaApi.entries.any { it.id == sample.protocol }
        val hold = if (!media && target.specsReady) target.textHold(id, sale, rates.discount) else null
        val usage = sample.usage
        fun amount(tariff: Tariff?, discount: BigDecimal?): String? {
            if (tariff == null || discount == null || usage == null || sample.calls == 0) return null
            if (!media && !SampleUsage().estimate(tariff, discount, sample.protocol).ready) return null
            // The purchase ledger can default an unpriced unit to zero. A confirmation cannot call it free.
            val exact = tariff.copy(defaultUnitPrice = null)
            val charge = if (media) priceNativeUsage(exact, discount, usage, emptyMap())
                else priceUsage(exact, discount, usage, emptyMap())
            return charge.amount?.toPlainString()
        }
        target.details(id, sample) + mapOf("region" to sample.region, "spec" to sample.spec, "calls" to sample.calls,
            "media" to media, "blocked" to sample.blocked, "priceSource" to (if (cost == null) "DEFAULT_ZERO" else "CARD"),
            "visionHold" to hold?.toPlainString(),
            "insufficientFunds" to (hold != null && !wallets.view(target.teamId).covers(hold)),
            "cardId" to cost?.versions?.get("cardId"), "currency" to cost?.currency, "amount" to amount(cost, BigDecimal.ONE),
            "saleMode" to rates.rule?.mode, "saleCurrency" to sale?.currency, "saleAmount" to amount(sale, rates.discount),
            "inputTokens" to usage?.get("inputTokens"), "outputTokens" to usage?.get("outputTokens"))
    }
}
