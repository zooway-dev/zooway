package org.zooway.control.pricing

import tools.jackson.databind.JsonNode
import java.math.BigDecimal

/** Calculate from reported native units; the caller resolves the versioned tariff and the team's discount. */
internal fun priceNativeUsage(tariff: Tariff, discount: BigDecimal, event: JsonNode, context: Map<String, Any?>): Charge {
    val detail = context + tariff.versions + mapOf("unit" to "NATIVE", "baseRates" to tariff.rates,
        "multiplier" to tariff.multiplier, "appliedDiscount" to discount,
        "unitRatesBeforeDiscount" to tariff.effectiveRates(), "payableRates" to tariff.effectiveRates().scaled(discount))
    val rates = tariff.rates.native
    val quantities = try {
        val usage = event.section("usage") ?: invalidNative("missing_usage")
        if (!event.path("usageFinal").let { it.isBoolean && it.booleanValue() }) invalidNative("usage_not_final")
        if (usage.path("_invalidMetering").asBoolean(false)) invalidNative("invalid_reported_metering")
        when (event.path("event").asString("")) {
            "inference_upstream_result" -> inferenceQuantities(event.path("api").asString(""), usage, rates)
            "realtime_response_usage" -> realtimeQuantities(usage, rates)
            "media_upstream_result" -> when (event.path("api").asString("")) {
                "openai-images", "dashscope-image-sync", "dashscope-image-async" -> imageQuantities(event, usage)
                "dashscope-video" -> videoQuantities(event, usage, rates)
                "ark-images" -> arkImageQuantities(event, usage, rates)
                "ark-video" -> arkVideoQuantities(event, usage)
                else -> invalidNative("unsupported_native_api")
            }
            else -> invalidNative("unsupported_native_event")
        }
    } catch (issue: NativeUsageIssue) {
        return Charge("missing_usage", tariff.currency, null, detail + ("reason" to issue.reason))
    }

    return priceNativeLines(tariff,discount,quantities,detail)
}

internal fun priceNativeLines(tariff: Tariff, discount: BigDecimal, quantities: List<NativeQuantity>,
                              detail: Map<String,Any?>): Charge {
    val rates = tariff.rates.native
    val lines = linkedMapOf<String, Map<String, Any?>>()
    var baseAmount = BigDecimal.ZERO
    for ((key, quantity, rateKeys) in quantities) {
        val rateKey = rateKeys.first()
        val unit = requireNotNull(nativeRateUnit(rateKey))
        val configured = rates[rateKey]
        val rate = configured ?: tariff.defaultUnitPrice
        if (rate == null && quantity.signum() != 0) return Charge("missing_price", tariff.currency, null,
            detail + mapOf("reason" to "missing_rate_$rateKey", "quantity" to quantity, "unit" to unit))
        val product = quantity * (rate ?: BigDecimal.ZERO)
        val base = if (unit == "PER_MILLION_TOKENS") product.movePointLeft(6) else product
        val before = base * tariff.multiplier
        lines[key] = mapOf("quantity" to quantity, "unit" to unit, "rateKeys" to rateKeys, "baseRate" to rate,
            "defaulted" to (configured == null && tariff.defaultUnitPrice != null),
            "baseAmount" to base, "amountBeforeDiscount" to before, "amount" to before * discount)
        baseAmount += base
    }
    val before = baseAmount * tariff.multiplier
    val amount = before * discount
    return Charge("priced", tariff.currency, amount, detail + mapOf("lines" to lines, "baseAmount" to baseAmount,
        "amountBeforeDiscount" to before, "discountAmount" to before - amount))
}

private fun imageQuantities(event: JsonNode, usage: JsonNode): List<NativeQuantity> {
    val input = usage.count("input_image_count")
    val modernOutput = usage.count("output_image_count")
    val output = agree(modernOutput, usage.count("image_count"), "image_count") ?: invalidNative("missing_output_image_count")
    agree(output, event.count("resultCount"), "returned_image_count")
    val width = agree(usage.count("output_width"), usage.count("width"), "image_width")
    val height = agree(usage.count("output_height"), usage.count("height"), "image_height")
    fun tier(name: String): String? = usage.get(name)?.takeUnless { it.isNull }?.let { value ->
        value.takeIf { it.isString }?.stringValue()?.takeIf(::validImageTier) ?: invalidNative("invalid_$name")
    }
    val inputTier = tier("input_image_type")
    val outputTier = tier("output_image_type")
    val modern = outboundModel(event).substringAfterLast('/').startsWith("qwen-image-3.") || input != null || modernOutput != null || inputTier != null || outputTier != null
    if (modern && input == null) invalidNative("missing_input_image_count")
    return buildList {
        if (input != null && input.signum() > 0) add(NativeQuantity("imageInput.${inputTier ?: invalidNative("missing_input_image_tier")}", input))
        if (output.signum() > 0) {
            if (width?.signum() == 0 || height?.signum() == 0) invalidNative("invalid_output_dimensions")
            val pixels = if (width != null && height != null) "${width}x${height}" else null
            val selected = outputTier ?: pixels ?: invalidNative("missing_output_image_tier")
            add(NativeQuantity("imageOutput.$selected", output))
        }
    }
}

private fun outboundModel(event: JsonNode): String = sequenceOf("providerModel", "outboundModel", "model", "publicModel")
    .mapNotNull { field -> event.get(field)?.takeIf { it.isString }?.stringValue() }.firstOrNull().orEmpty()

internal fun billableVideoSeconds(usage: JsonNode): BigDecimal {
    val duration = usage.seconds("duration") ?: invalidNative("missing_duration")
    // Models use different rules to calculate these components. Only duration is the provider's billable seconds.
    usage.seconds("input_video_duration")
    usage.seconds("output_video_duration")
    val input = usage.count("input_seconds")
    val output = usage.count("output_seconds")
    val total = usage.count("total_seconds")
    if ((total != null && total.compareTo(duration) != 0) ||
        (input != null && input > duration) || (output != null && output > duration) ||
        (input != null && output != null && (input + output).compareTo(duration) != 0)) invalidNative("conflicting_video_seconds")
    if (usage.count("video_count")?.signum() == 0 && duration.signum() > 0) invalidNative("conflicting_video_count")
    return duration
}

private fun videoQuantities(event: JsonNode, usage: JsonNode, rates: Map<String, BigDecimal>): List<NativeQuantity> {
    val duration = billableVideoSeconds(usage)
    fun resolution(key: String): String? = usage.get(key)?.takeUnless { it.isNull }?.let {
        if (!it.isString && !it.isIntegralNumber) invalidNative("invalid_$key")
        videoTier(it.asString("")) ?: invalidNative("invalid_$key")
    }
    val tier = agree(resolution("SR"), resolution("resolution"), "video_resolution")
    val images = usage.count("image_count")
    val minimax = outboundModel(event).removePrefix("bailian/").equals("MiniMax/MiniMax-H3", ignoreCase = true)
    if (minimax && images == null) invalidNative("missing_video_input_image_count")
    if (!minimax && images != null && images.signum() > 0) invalidNative("unrecognized_video_image_meter")
    return buildList {
        if (duration.signum() > 0) {
            val base = rates["videoSecond"]
            val key = when {
                tier != null && ("videoSecond.$tier" in rates || base == null) -> "videoSecond.$tier"
                tier == null && rates.any { (k, v) -> k.startsWith("videoSecond.") && (base == null || base.compareTo(v) != 0) } ->
                    invalidNative("missing_video_resolution")
                else -> "videoSecond"
            }
            add(NativeQuantity(key, duration))
        }
        if (minimax && images != null && images.signum() > 0) add(NativeQuantity("videoInputImage", images))
    }
}
