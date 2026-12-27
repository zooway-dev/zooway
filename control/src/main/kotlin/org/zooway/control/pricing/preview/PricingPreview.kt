package org.zooway.control.pricing.preview

import org.zooway.common.i18n.uiText
import org.zooway.common.access.BusinessPool
import org.zooway.common.billing.RealtimeFunding
import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.GeminiAction
import org.zooway.common.catalog.InferenceApi
import org.zooway.control.http.badInput
import org.zooway.control.http.label
import org.zooway.control.pricing.Charge
import org.zooway.control.pricing.NativeQuantity
import org.zooway.control.pricing.NativeUsageIssue
import org.zooway.control.pricing.Rates
import org.zooway.control.pricing.Tariff
import org.zooway.control.pricing.inferenceQuantities
import org.zooway.control.pricing.mediaLimitJson
import org.zooway.control.pricing.nativeRateUnit
import org.zooway.control.pricing.prepaidImageApis
import org.zooway.control.pricing.priceNativeLines
import org.zooway.control.pricing.priceUsage
import org.zooway.control.pricing.seedreamTiers
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

internal data class PricingPreviewInput(
    val teamId: UUID? = null, val targetMode: String? = null,
    val publicModel: String? = null, val api: String? = null, val businessId: String? = null, val at: Instant? = null,
    val inputTokens: Long? = null, val cacheHitTokens: Long? = null, val outputTokens: Long? = null,
    val unit: String? = null, val quantity: BigDecimal? = null,
) {
    val proposedGrant get() = targetMode == "proposed_team_grant"
    val product get() = targetMode == "personal_product"

    /** Request logs use public resource paths. Publication and business-pool selectors use protocol IDs. */
    fun protocol(): String? {
        val name = api ?: return null
        val path = name.removePrefix("/v1/").removePrefix("/")
        if (path == "gemini/${GeminiAction.GENERATE.wire}" || path == "gemini/${GeminiAction.STREAM.wire}") return ChatApi.GEMINI.profile
        return ChatApi.entries.firstOrNull { it.path == path }?.profile
            ?: InferenceApi.entries.firstOrNull { it.resource == "/$path" }?.id ?: name
    }

    fun sample(): SampleUsage {
        if (proposedGrant) {
            // The grant replays this server-owned sample at the current time for exactly one proposal.
            if (teamId == null || publicModel == null || api == null || at != null || businessId != null ||
                inputTokens != null || cacheHitTokens != null || outputTokens != null || unit != null || quantity != null)
                badInput(uiText("pricing.grantInput"))
            return copy(targetMode = "team", inputTokens = 1000, outputTokens = 500).sample()
        }
        if (product && publicModel == null || teamId == null && targetMode != "new_personal_user" && !product ||
            teamId != null && targetMode !in listOf(null,"team"))
            badInput(uiText("pricing.subject"))
        if (businessId != null && !BusinessPool.validBusinessId(businessId)) badInput(uiText("pricing.businessId"))
        if (publicModel != null && label(publicModel, 256) != publicModel || api != null && label(api, 128) != api)
            badInput(uiText("pricing.whitespace"))
        val text = inputTokens != null || cacheHitTokens != null || outputTokens != null
        if (unit != null || quantity != null) {
            if (text || unit == null || quantity == null || unit.length > 96) badInput(uiText("pricing.sample"))
            val meter = nativeRateUnit(unit) ?: badInput(uiText("pricing.nativeUnit"))
            if (quantity.signum() < 0 || quantity.scale() !in 0..18 || quantity.precision() > 36 ||
                quantity > BigDecimal.valueOf(Long.MAX_VALUE) || meter != "PER_SECOND" && quantity.stripTrailingZeros().scale() > 0)
                badInput(uiText("pricing.quantity"))
            val keys = if (unit.startsWith("videoSecond.")) listOf(unit, "videoSecond") else listOf(unit)
            return SampleUsage(native = NativeQuantity(unit, quantity, keys))
        }
        if (!text) return SampleUsage()
        val input = inputTokens ?: 0L
        val hit = cacheHitTokens ?: 0L
        val output = outputTokens ?: 0L
        if (input < 0 || output < 0 || hit !in 0..input || output > Long.MAX_VALUE - input)
            badInput(uiText("pricing.tokens"))
        return SampleUsage(tokens = mediaLimitJson.createObjectNode().apply {
            put("status", "consistent")
            put("inputTokens", input)
            put("cacheHitTokens", hit)
            put("cacheMissTokens", input - hit)
            put("cacheWriteTokens", 0L)
            put("cacheWrite1hTokens", 0L)
            put("outputTokens", output)
            put("totalTokens", input + output)
        })
    }
}

internal val realtimeUnits = setOf("textInput", "audioInput", "cachedTextInput", "cachedAudioInput", "textOutput", "audioOutput")

/** A native sample is one billable component. Do not infer dimensions, duration or a transcript from another unit. */
internal data class SampleUsage(val tokens: JsonNode? = null, val native: NativeQuantity? = null) {
    fun appliesTo(api: String, provider: String): Boolean {
        val text = api == "openai-batch" || ChatApi.entries.any { it.profile == api }
        val key = native?.key ?: return tokens == null || text
        return when {
            text -> api == "openai-responses" && key == "searchCall" ||
                api != "openai-batch" && provider == "volcengine-ark-beijing" && key.substringBefore('.') in setOf("flex", "fast", "scale")
            api == "ark-images" -> key == "imageInput" || key == "imageOutput" || seedreamTiers.any { key == "imageOutput.${it}px" }
            api in prepaidImageApis -> key.startsWith("imageInput.") || key.startsWith("imageOutput.") && !key.endsWith("px")
            api == "dashscope-video" -> key.startsWith("videoSecond") || key == "videoInputImage"
            api == "ark-video" -> key.startsWith("videoOutputTokens.") || key == "searchCall"
            api == RealtimeFunding.API -> key in realtimeUnits || key == "searchCall"
            api in InferenceApi.IDS && key == "inferenceCall" -> true
            api == InferenceApi.EMBEDDINGS.id -> key == "textInput" || key == "cachedTextInput"
            api == InferenceApi.RERANK.id -> key == "rerankSearchUnit"
            api == InferenceApi.SPEECH.id -> key == "speechCharacter"
            api == InferenceApi.TRANSCRIPTIONS.id || api == InferenceApi.TRANSLATIONS.id -> key == "transcriptionSecond"
            else -> false
        }
    }

    private fun charge(tariff: Tariff, discount: BigDecimal, api: String): Charge? = when {
        tokens != null -> priceUsage(tariff, discount, tokens, emptyMap())
        native != null -> {
            val rates = tariff.rates.native
            val lines = when {
                api in InferenceApi.IDS && native.key != "inferenceCall" -> inferenceQuantities(api, inferenceMeter(native), rates)
                api in InferenceApi.IDS && native.key !in rates -> throw NativeUsageIssue("missing_inference_units")
                native.key == "videoSecond" && rates.any { (key, price) ->
                    key.startsWith("videoSecond.") && rates["videoSecond"]?.compareTo(price) != 0
                } -> throw NativeUsageIssue("missing_video_resolution")
                // priceNativeLines charges the first selected key. Procurement and sale can use different tiers.
                else -> listOf(native.copy(rateKeys = listOf(native.rateKeys.firstOrNull(rates::containsKey) ?: native.key)))
            }
            priceNativeLines(tariff, discount, lines, emptyMap())
        }
        else -> null
    }

    /** Use the real per-call priority for each side. An explicit embedding unit selects either all hits or all misses. */
    private fun inferenceMeter(line: NativeQuantity) = mediaLimitJson.createObjectNode().apply {
        put("calls", 1)
        when (line.key) {
            "textInput", "cachedTextInput" -> {
                val report = putObject("reported")
                report.put("input_tokens", line.quantity.longValueExact())
                report.putObject("input_tokens_details").put("cached_tokens", if (line.key == "cachedTextInput") line.quantity.longValueExact() else 0L)
            }
            "speechCharacter" -> put("input_characters", line.quantity.longValueExact())
            "transcriptionSecond" -> put("duration", line.quantity)
            "rerankSearchUnit" -> putObject("reported").put("search_units", line.quantity.longValueExact())
        }
    }

    fun estimate(tariff: Tariff?, discount: BigDecimal?, api: String): Estimate {
        if (tariff == null || discount == null) return Estimate()
        val result = try { charge(tariff, discount, api) } catch (issue: NativeUsageIssue) {
            return Estimate(tariff.currency, issue = issue.reason)
        }
        // Accounting can use zero for an unpriced purchase unit. The simulator must also flag that missing cost.
        val exact = if (result != null && tariff.defaultUnitPrice != null) charge(tariff.copy(defaultUnitPrice = null), discount, api) else result
        val issue = if (exact == null) null else exact.detail["reason"]?.toString()
        val ready = if (exact != null) exact.status == "priced" else hasRates(tariff, api)
        return Estimate(tariff.currency, result?.amount, ready, issue)
    }

    private fun hasRates(tariff: Tariff, api: String): Boolean {
        val rates = tariff.rates
        val units = rates.native.keys
        return when {
            ChatApi.entries.any { it.profile == api } || api == "openai-batch" ->
                rates.cacheHit != null && rates.cacheMiss != null && rates.output != null
            api == "ark-images" -> "imageOutput" in units || seedreamTiers.all { "imageOutput.${it}px" in units }
            api in prepaidImageApis -> units.any { it.startsWith("imageOutput.") && !it.endsWith("px") }
            api == "dashscope-video" -> units.any { it == "videoSecond" || it.startsWith("videoSecond.") }
            api == "ark-video" -> units.any { it.startsWith("videoOutputTokens.") }
            api == RealtimeFunding.API -> units.containsAll(realtimeUnits)
            api in InferenceApi.IDS && "inferenceCall" in units -> true
            api == InferenceApi.EMBEDDINGS.id -> "textInput" in units
            api == InferenceApi.RERANK.id -> "rerankSearchUnit" in units
            api == InferenceApi.SPEECH.id -> "speechCharacter" in units
            api == InferenceApi.TRANSCRIPTIONS.id || api == InferenceApi.TRANSLATIONS.id ->
                "transcriptionSecond" in units || units.containsAll(listOf("audioInput", "textInput", "textOutput"))
            else -> false
        }
    }
}

internal data class Estimate(val currency: String? = null, val amount: BigDecimal? = null, val ready: Boolean = false,
                             val issue: String? = null)

internal data class PricingPreview(
    val teamId: UUID?, val targetMode: String, val at: Instant, val groupId: String?, val tags: Set<String>,
    val models: List<Model>, val settlementCurrency: String?,
    val grantRevision: String? = null,
    val catalogRevision: String? = null,
) {
    data class Model(
        val publicModel: String, val authorized: Boolean, val reasons: List<String>,
        val apis: List<Protocol> = emptyList(), val ruleId: String? = null, val mode: String? = null,
        val matchedTag: String? = null, val matchedGroup: String? = null, val discount: BigDecimal? = null,
    )

    data class Protocol(val api: String, val poolId: UUID?, val endpoints: List<Endpoint>, val reasons: List<String>)

    data class Endpoint(
        val endpointId: String, val priority: Int?, val conversion: Boolean,
        val priceSource: String, val purchaseCardId: String?, val purchaseReady: Boolean,
        val purchaseCurrency: String?, val purchaseAmount: BigDecimal?,
        val saleMode: String?, val saleCardId: String?, val saleReady: Boolean, val currency: String?,
        val saleAmount: BigDecimal?, val grossProfit: BigDecimal?, val reasons: List<String>, val admissionIssues: List<String>,
        val saleUnitRates: Rates? = null,
    )
}
