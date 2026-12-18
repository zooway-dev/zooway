package org.zooway.control.pricing

import org.springframework.http.HttpStatus
import org.slf4j.LoggerFactory
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal

internal data class PrepaidChatQuote(val currency: String, val amount: BigDecimal, val maxOutputTokens: Long, val maxInputTokens: Long)
internal data class PrepaidEndpoint(val id: String, val provider: String, val contextWindow: Long, val maxOutputTokens: Long)
internal val prepaidChatApis = setOf("openai-chat", "openai-responses", "anthropic-messages", "google-gemini")

internal fun unavailablePrepaidPrice(message: String): Nothing {
    // These messages describe our tariff and model configuration. Provider bodies and client input are not passed here.
    LoggerFactory.getLogger("org.zooway.control.pricing").warn("wallet_reserve_rejected stage=pricing reason={}", message)
    throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, message)
}

/** Cached, ordinary and cache-write inputs are mutually exclusive parts of the same admitted context. */
internal fun prepaidTextAmount(tariff: Tariff, discount: BigDecimal, endpoint: PrepaidEndpoint, outputLimit: Long,
                               inputTokens: Long = endpoint.contextWindow, webSearch: Boolean = false): BigDecimal {
    // This is a monetary allowance for one successful search, not a limit on the provider's tool calls.
    val search = if (webSearch) tariff.rates.native["searchCall"]
        ?: unavailablePrepaidPrice("Configure rates.native.searchCall per successful web_search call") else BigDecimal.ZERO
    fun estimate(rates: Rates): BigDecimal {
        val hit = rates.cacheHit ?: tariff.defaultUnitPrice ?: unavailablePrepaidPrice("Missing prepaid cache-hit input rate")
        val miss = rates.cacheMiss ?: tariff.defaultUnitPrice ?: unavailablePrepaidPrice("Missing prepaid cache-miss input rate")
        val output = rates.output ?: tariff.defaultUnitPrice ?: unavailablePrepaidPrice("Missing prepaid output rate")
        val input = maxOf(hit, miss, rates.cacheWrite ?: miss, rates.cacheWrite1h ?: miss)
        val tokens = (input * inputTokens.toBigDecimal() + output * outputLimit.toBigDecimal()).movePointLeft(6)
        return (tokens + search) * tariff.multiplier * discount
    }
    var maximum = estimate(tariff.rates)
    // Ark bills the tier actually delivered. Even an explicitly requested tier can differ from the reported one.
    if (endpoint.provider == "volcengine-ark-beijing") {
        for (tier in listOf("flex", "fast", "scale")) {
            maximum = maximum.max(estimate(tariff.rates.forArkTier(tier)))
        }
    }
    return maximum
}
