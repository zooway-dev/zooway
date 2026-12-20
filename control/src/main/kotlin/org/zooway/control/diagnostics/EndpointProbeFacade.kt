package org.zooway.control.diagnostics

import org.zooway.common.i18n.uiText
import org.zooway.common.delegation.ProbeEstimate
import org.zooway.common.delegation.ProbeLimits
import org.zooway.common.media.MediaApi
import org.zooway.control.http.conflict
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.pricing.lookup.EndpointCostsQuery
import java.time.Instant
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException

@Component
internal class EndpointProbeFacade(private val endpoints: EndpointProbeQuery, private val costs: EndpointCostsQuery,
                                    private val prices: PricingQuery) {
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

    fun estimate(id: String, sample: ProbeEstimate): Map<String, Any?> {
        val target = endpoints.target(id, sample)
        if (target.revision != sample.catalogRevision) conflict(uiText("probe.refresh"))
        val at = Instant.now()
        val cost = costs.costs(id, at).single()
        val media = MediaApi.entries.any { it.id == sample.protocol }
        // Missing cards are deliberately distinct from a configured free tier in an operator confirmation.
        val usage = sample.usage
        val charge = when {
            cost["priceSource"] != "CARD" || usage == null || sample.calls == 0 -> null
            media -> prices.purchaseNative(id, at, usage)
            else -> prices.purchase(id, at, usage)
        }
        return mapOf("endpointId" to id, "protocol" to sample.protocol, "publicModel" to sample.publicModel,
            "providerId" to target.provider, "providerModel" to target.model, "region" to sample.region,
            "catalogRevision" to target.revision.toString(), "spec" to sample.spec, "calls" to sample.calls,
            "media" to media, "blocked" to sample.blocked, "priceSource" to cost["priceSource"],
            "cardId" to cost["cardId"], "currency" to cost["currency"], "amount" to charge?.amount?.toPlainString(),
            "inputTokens" to usage?.get("inputTokens"), "outputTokens" to usage?.get("outputTokens"))
    }
}
