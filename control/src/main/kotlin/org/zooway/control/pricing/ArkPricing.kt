package org.zooway.control.pricing

import tools.jackson.databind.JsonNode
import java.math.BigDecimal

// Seedream 5.5 charges each successful layer by its own pixel count, including the background.
internal val seedreamTiers = listOf(2_610_000L, 4_630_000L)
internal const val SEEDREAM_FLASH = "doubao-seedream-5-0-flash-260915"
internal const val SEEDREAM_55 = "doubao-seedream-5-5-261028"

internal fun arkImageQuantities(event: JsonNode, usage: JsonNode, rates: Map<String, BigDecimal>): List<NativeQuantity> {
    val count = usage.count("generated_images") ?: invalidNative("missing_generated_images")
    agree(count, event.count("resultCount"), "generated_images")
    val input = usage.count("input_images")
    // Use the catalog model even when the wire model is a provisioned ep-*.
    val model = event.path("providerModel").asString("").ifEmpty {
        event.path("endpointId").asString("").removePrefix("ark-").ifEmpty { event.path("outboundModel").asString("") }
    }
    val flash = model == SEEDREAM_FLASH
    if (!flash && model != SEEDREAM_55) invalidNative("unrecognized_seedream_tariff")
    val sizes = usage.get("output_sizes")?.takeUnless { it.isNull }
    if (sizes != null && (!sizes.isArray || BigDecimal.valueOf(sizes.size().toLong()) != count)) invalidNative("conflicting_output_sizes")
    return buildList {
        if (!flash || "imageInput" in rates) {
            add(NativeQuantity("imageInput", input ?: invalidNative("missing_input_images")))
        }
        if (count.signum() == 0) return@buildList
        val uniform = flash || ("imageOutput" in rates && seedreamTiers.none { "imageOutput.${it}px" in rates })
        if (uniform) {
            add(NativeQuantity("imageOutput", count))
            return@buildList
        }
        val quantities = linkedMapOf<String, Long>()
        for (size in sizes ?: invalidNative("missing_output_sizes")) {
            val pixels = pixelCount(size)
            val tier = seedreamTiers.firstOrNull { pixels <= it } ?: invalidNative("unsupported_output_size")
            val key = "imageOutput.${tier}px"
            quantities[key] = quantities.getOrDefault(key, 0) + 1
        }
        quantities.forEach { (key, quantity) -> add(NativeQuantity(key, quantity.toBigDecimal())) }
    }
}

private fun pixelCount(size: JsonNode): Long {
    val label = size.takeIf { it.isString }?.stringValue() ?: invalidNative("invalid_output_sizes")
    val separator = label.indexOf('x')
    if (label.length !in 3..21 || separator !in 1 until label.lastIndex) invalidNative("invalid_output_sizes")
    fun side(value: String) = value.takeIf { text -> text.all { it in '0'..'9' } }
        ?.toIntOrNull()?.takeIf { it > 0 } ?: invalidNative("invalid_output_sizes")
    return side(label.substring(0, separator)).toLong() * side(label.substring(separator + 1))
}

internal fun arkVideoQuantities(event: JsonNode, usage: JsonNode): List<NativeQuantity> {
    val tokens = agree(usage.count("completion_tokens"), usage.count("total_tokens"), "video_output_tokens")
        ?: invalidNative("missing_video_output_tokens")
    if (usage.hasNonNull("service_tier") && usage.path("service_tier").asString("") != "default") invalidNative("unsupported_video_service_tier")
    if (usage.hasNonNull("resolution") && usage.path("resolution").asString("") !in setOf("480p", "720p")) invalidNative("unsupported_video_resolution")
    return buildList {
        if (tokens.signum() > 0) {
            val input = usage.get("has_input_video")?.takeIf { it.isBoolean } ?: invalidNative("missing_video_input_type")
            val key = if (input.booleanValue()) "videoOutputTokens.withVideo" else "videoOutputTokens.withoutVideo"
            add(NativeQuantity(key, tokens))
        }
        val searches = usage.section("tool_usage")?.count("web_search")
        if (searches == null && event.path("webSearchRequested").asBoolean(false)) invalidNative("missing_search_count")
        if (searches != null) add(NativeQuantity("searchCall", searches))
    }
}
