package org.zooway.control.pricing

import org.zooway.common.billing.RealtimeFunding
import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.InferenceApi
import org.zooway.common.media.MediaPrepaidLimits

internal val realtimeUnits = setOf("textInput", "audioInput", "cachedTextInput", "cachedAudioInput", "textOutput", "audioOutput")

/** Procurement hints only. The quote and the grant revision still use the original sample and admission rules. */
internal data class PurchaseTarget(
    val provider: String, val model: String, val limits: Map<String, MediaPrepaidLimits> = emptyMap(),
) {
    fun missing(rates: Rates, api: String): List<String> {
        if (provider == "volcengine-ark-beijing" && api in prepaidChatApis) {
            // As in prepaidTextAmount, Ark may deliver a different tier. 'auto' uses the scale rates.
            return rates.missingBaseRates(api).orEmpty() + listOf("flex", "fast", "scale").flatMap { tier ->
                rates.forArkTier(tier).missingBaseRates(api).orEmpty().map { "$tier.$it" }
            }
        }
        val bound = limits[api]
        val imageInput = (bound?.maxInputImages() ?: 0) > 0
        val units = rates.native.keys
        if (api == "ark-video") return buildList {
            if ("videoOutputTokens.withoutVideo" !in units) add("videoOutputTokens.withoutVideo")
            if (bound?.allowVideoInput() == true && "videoOutputTokens.withVideo" !in units) add("videoOutputTokens.withVideo")
        }
        if (api == "dashscope-video" && bound != null) return buildList {
            val key = dashScopeSecondKey(bound.videoResolution(), units)
            if (key !in units) add(key)
            if (imageInput && chargesVideoImages(model) && "videoInputImage" !in units) add("videoInputImage")
        }
        if (api == "ark-images" && (model == SEEDREAM_FLASH || model == SEEDREAM_55)) {
            // Flash ignores pixel tiers. For 5.5, any tier switches all output to tiered pricing.
            val tiers = seedreamTiers.map { "imageOutput.${it}px" }
            return buildList {
                if (model == SEEDREAM_55 && imageInput && "imageInput" !in units) add("imageInput")
                if (model == SEEDREAM_55 && tiers.any(units::contains)) addAll(tiers - units)
                else if ("imageOutput" !in units) add("imageOutput")
            }
        }
        if (api in prepaidImageApis && api != "ark-images") {
            val size = bound?.imageSize()
            val outputs = qwenImageOutputs(model, size)
            if (outputs != null) return (if (imageInput) outputs + qwenImageInputs else outputs) - units
            if (size != null) return listOf("imageOutput.$size") - units
        }
        return rates.missingBaseRates(api).orEmpty()
    }
}

/** Same minimum as a quote without a sample. Null means this API has no coverage test.
 * Zero is a price. Optional cache writes fall back to the ordinary input rate. */
internal fun Rates.missingBaseRates(api: String): List<String>? {
    if (api == "openai-batch" || ChatApi.entries.any { it.profile == api }) return buildList {
        if (cacheHit == null) add("cacheHit")
        if (cacheMiss == null) add("cacheMiss")
        if (output == null) add("output")
    }
    val units = native.keys
    fun required(key: String, covered: Boolean = key in units) = if (covered) emptyList() else listOf(key)
    return when {
        api == "ark-images" -> {
            val tiers = seedreamTiers.map { "imageOutput.${it}px" }
            if ("imageOutput" in units || tiers.none(units::contains)) required("imageOutput") else tiers - units
        }
        api in prepaidImageApis -> required("imageOutput", units.any { it.startsWith("imageOutput.") && !it.endsWith("px") })
        api == "dashscope-video" -> required("videoSecond", units.any { it == "videoSecond" || it.startsWith("videoSecond.") })
        api == "ark-video" -> required("videoOutputTokens", units.any { it.startsWith("videoOutputTokens.") })
        api == RealtimeFunding.API -> realtimeUnits.filterNot(units::contains)
        api in InferenceApi.IDS && "inferenceCall" in units -> emptyList()
        api == InferenceApi.EMBEDDINGS.id -> required("textInput")
        api == InferenceApi.RERANK.id -> required("rerankSearchUnit")
        api == InferenceApi.SPEECH.id -> required("speechCharacter")
        api == InferenceApi.TRANSCRIPTIONS.id || api == InferenceApi.TRANSLATIONS.id -> {
            val tokens = listOf("audioInput", "textInput", "textOutput")
            if ("transcriptionSecond" in units || tokens.none(units::contains)) required("transcriptionSecond") else tokens - units
        }
        else -> null
    }
}
