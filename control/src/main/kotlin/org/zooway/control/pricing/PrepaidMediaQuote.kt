package org.zooway.control.pricing

import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.catalog.InferenceApi
import org.zooway.control.http.badInput
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal

internal data class PrepaidMediaQuote(val currency: String, val amount: BigDecimal, val limits: MediaPrepaidLimits)
internal val prepaidImageApis = setOf("openai-images", "dashscope-image-sync", "dashscope-image-async", "ark-images")
internal val prepaidMediaApis = prepaidImageApis + setOf("dashscope-video", "ark-video") + InferenceApi.IDS
internal val mediaLimitJson = JsonMapper.builder().build()

private fun pixels(size: String): Long? {
    val parts = size.split('x', limit = 2)
    if (parts.size != 2 || parts.any { part -> part.length !in 1..5 || part.first() == '0' || part.any { it !in '0'..'9' } }) return null
    return parts.first().toLong() * parts.last().toLong()
}

// Procurement coverage and the prepaid upper bound must select the same physical units.
private val qwenOutputs = listOf("imageOutput.qima_output_1k", "imageOutput.qima_output_2k")
internal val qwenImageInputs = listOf("imageInput.qima_input_1k", "imageInput.qima_input_2k")
internal fun qwenImageOutputs(model: String, size: String?): List<String>? {
    if (!model.substringAfterLast('/').startsWith("qwen-image-3.")) return null
    if (size == null) return qwenOutputs
    return listOf(if (pixels(size)!! <= 2_250_000L) qwenOutputs.first() else qwenOutputs.last())
}

internal fun dashScopeSecondKey(resolution: String?, units: Set<String>): String {
    val tier = resolution?.let { "videoSecond.$it" }
    return if (tier != null && tier in units) tier else "videoSecond"
}

internal fun chargesVideoImages(model: String) = model.removePrefix("bailian/").equals("MiniMax/MiniMax-H3", true)

internal fun validateMediaLimits(api: String, limits: MediaPrepaidLimits) {
    if (limits.target() != null || limits.inference() != null) badInput("Control assigns the prepaid target and request grant")
    if (api in InferenceApi.IDS) {
        if (limits.maxOutputImages() != null || limits.maxInputImages() != null || limits.maxVideoSeconds() != null ||
            limits.maxVideoTokens() != null || limits.allowVideoInput() != null || limits.imageSize() != null || limits.videoResolution() != null)
            badInput("Unexpected media bounds for specialized inference")
        val convention = when (api) {
            InferenceApi.EMBEDDINGS.id -> "byte-bpe"
            InferenceApi.RERANK.id -> "cohere-search"
            InferenceApi.TRANSCRIPTIONS.id, InferenceApi.TRANSLATIONS.id -> "single-block-tokens"
            else -> null
        }
        if (limits.inferenceMeter() != null && limits.inferenceMeter() != convention)
            badInput("Invalid inference meter for this API")
        return
    }
    if (limits.inferenceMeter() != null) badInput("Unexpected inference meter for this media API")
    if (api !in prepaidMediaApis || (limits.maxInputImages() ?: 0) !in 0..100) badInput("Invalid prepaid media API or input image limit")
    if (api in prepaidImageApis) {
        val maxImages = if (api == "ark-images") 100 else 6
        if ((limits.maxOutputImages() ?: 0) !in 1..maxImages || limits.maxVideoSeconds() != null || limits.maxVideoTokens() != null ||
            limits.allowVideoInput() == true || limits.videoResolution() != null) badInput("Invalid prepaid image limits")
        if (limits.imageSize()?.let { pixels(it) == null } == true) badInput("Expected imageSize in WIDTHxHEIGHT format")
    } else {
        val seconds = limits.maxVideoSeconds()
        if (seconds == null || seconds <= 0 || limits.maxOutputImages() != null || limits.imageSize() != null) badInput("Invalid prepaid video limits")
        if (api == "ark-video" && (seconds !in 4..30 || (limits.maxVideoTokens() ?: 0) < 1)) badInput("Configure Seedance's output seconds and supplier token ceiling")
        if (api == "dashscope-video" && limits.maxVideoTokens() != null) badInput("DashScope bills video seconds")
        val resolution = limits.videoResolution()
        if (resolution != null && (nativeRateUnit("videoSecond.$resolution") == null ||
                (api == "ark-video" && resolution !in setOf("480p", "720p")))) badInput("Invalid prepaid video resolution")
    }
}

internal fun prepaidMediaAmount(api: String, model: String, limits: MediaPrepaidLimits, tariff: Tariff, discount: BigDecimal): BigDecimal {
    val rates = tariff.rates.native
    fun rate(key: String) = rates[key] ?: tariff.defaultUnitPrice ?: unavailablePrepaidPrice("Missing prepaid media rate: $key")
    val input = (limits.maxInputImages() ?: 0).toBigDecimal()
    val output = (limits.maxOutputImages() ?: 0).toBigDecimal()
    val base = when (api) {
        in InferenceApi.IDS -> inferenceUpperAmount(limits.inference(), rates, tariff.defaultUnitPrice)
        "ark-images" -> {
            val layeredModel = model == SEEDREAM_55
            if (!layeredModel && model != SEEDREAM_FLASH) unavailablePrepaidPrice("Unknown Seedream image tariff")
            val tiered = layeredModel && seedreamTiers.any { "imageOutput.${it}px" in rates }
            val outRate = if (tiered) seedreamTiers.maxOf { rate("imageOutput.${it}px") } else rate("imageOutput")
            val inRate = if (input.signum() > 0 && (layeredModel || "imageInput" in rates)) rate("imageInput") else BigDecimal.ZERO
            output * outRate + input * inRate
        }
        "openai-images", "dashscope-image-sync", "dashscope-image-async" -> {
            val size = limits.imageSize()
            val outputs = qwenImageOutputs(model, size)
            if (outputs != null) {
                val outRate = outputs.maxOf { rate(it) }
                // Resellers can meter reference images independently. Cover both input buckets even for a fixed output size.
                val inRate = if (input.signum() > 0) qwenImageInputs.maxOf { rate(it) } else BigDecimal.ZERO
                output * outRate + input * inRate
            } else {
                if (size == null) unavailablePrepaidPrice("A fixed prepaid imageSize is required for pixel-based pricing")
                if (input.signum() > 0 && !model.substringAfterLast('/').startsWith("qwen-image-2.1"))
                    unavailablePrepaidPrice("No prepaid reference-image tariff for this image model")
                output * rate("imageOutput.$size")
            }
        }
        "dashscope-video" -> {
            // Wan 3.0 caps the sum of reference and output video at 30 seconds. A URL supplies no trustworthy duration.
            if (limits.allowVideoInput() == true &&
                (model !in setOf("wan3.0-video", "wan3.0-video-prime") || limits.maxVideoSeconds() < 30)) {
                unavailablePrepaidPrice("Reference video requires the verified Wan 3.0 total input/output bound of 30 seconds")
            }
            val requested = limits.videoResolution()
            if (model.removePrefix("bailian/").startsWith("kling/") && requested != null && requested !in setOf("720p", "1080p"))
                unavailablePrepaidPrice("Prepaid Kling endpoints support the 720p and 1080p modes")
            val second = if (requested == null) {
                rates.filterKeys { it.startsWith("videoSecond.") }.values.fold(rate("videoSecond"), BigDecimal::max)
            } else rate(dashScopeSecondKey(requested, rates.keys))
            val inRate = if (input.signum() > 0 && chargesVideoImages(model))
                rate("videoInputImage") else BigDecimal.ZERO
            second * limits.maxVideoSeconds().toBigDecimal() + input * inRate
        }
        "ark-video" -> {
            val without = rate("videoOutputTokens.withoutVideo")
            val highest = if (limits.allowVideoInput() == true) without.max(rate("videoOutputTokens.withVideo")) else without
            highest.multiply(limits.maxVideoTokens().toBigDecimal()).movePointLeft(6)
        }
        else -> unavailablePrepaidPrice("Unknown prepaid media API")
    }
    return base * tariff.multiplier * discount
}

/** Missing evidence remains pending in native pricing; an observed quantity beyond the authorization is a disagreement. */
internal fun prepaidMediaUsageExceeds(event: JsonNode, api: String, limits: MediaPrepaidLimits): Boolean {
    val usage = event.path("usage")
    fun over(value: JsonNode?, limit: Number?) = value?.isNumber == true && value.decimalValue() > BigDecimal.valueOf(limit?.toLong() ?: 0)
    return when (api) {
        in InferenceApi.IDS -> !usage.path("calls").let { it.isIntegralNumber && it.canConvertToInt() && it.intValue() == 1 } ||
            limits.inference()?.let { measuredInferenceExceeds(usage, it) } == true
        in prepaidImageApis -> listOf("output_image_count", "image_count", "generated_images").any { over(usage.get(it), limits.maxOutputImages()) } ||
            over(event.get("resultCount"), limits.maxOutputImages()) ||
            listOf("input_images", "input_image_count").any { over(usage.get(it), limits.maxInputImages()) } ||
            (api != "ark-images" && imageSizeExceeds(usage, limits.imageSize()))
        "dashscope-video" -> over(usage.get("duration"), limits.maxVideoSeconds()) || over(usage.get("image_count"), limits.maxInputImages()) ||
            over(usage.get("video_count"), 1) || (limits.allowVideoInput() != true &&
                (usage.path("reference_type").asString("") == "video" || listOf("input_video_duration", "input_seconds").any { over(usage.get(it), 0) })) ||
            (limits.videoResolution() != null && listOf("SR", "resolution").any {
                usage.hasNonNull(it) && videoTier(usage.path(it).asString("")) != limits.videoResolution()
            })
        "ark-video" -> listOf("total_tokens", "completion_tokens").any { over(usage.get(it), limits.maxVideoTokens()) } ||
            over(usage.path("tool_usage").get("web_search"), 0) || (limits.allowVideoInput() != true && usage.path("has_input_video").asBoolean(false)) ||
            (limits.videoResolution() != null && usage.hasNonNull("resolution") && usage.path("resolution").asString("") != limits.videoResolution())
        else -> true
    }
}

private fun imageSizeExceeds(usage: JsonNode, size: String?): Boolean {
    // Qwen 3 prices by tier; the pixel-based contract (Qwen 2.1) uses the exact dimensions as its rate key.
    val tier = usage.get("output_image_type")?.takeIf { it.isString }?.stringValue()
    if (tier != null && tier !in setOf("qima_output_1k", "qima_output_2k")) return true
    if (size == null) return false
    if (tier != null) return tier != (if ((pixels(size) ?: 0L) <= 2_250_000L) "qima_output_1k" else "qima_output_2k")
    val width = usage.get("output_width") ?: usage.get("width")
    val height = usage.get("output_height") ?: usage.get("height")
    return width?.isIntegralNumber == true && height?.isIntegralNumber == true && "${width}x${height}" != size
}
