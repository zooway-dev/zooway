package org.zooway.control.pricing

import tools.jackson.databind.JsonNode
import java.math.BigDecimal

private val zero = BigDecimal.ZERO
private val maxCount = BigDecimal.valueOf(Long.MAX_VALUE)
private data class Split(val total: BigDecimal?, val first: BigDecimal?, val second: BigDecimal?)

/** Complete only a proven two-part total. Missing values remain unknown unless a sum, difference or zero fixes them. */
private fun split(reported: BigDecimal?, one: BigDecimal?, two: BigDecimal?, label: String): Split {
    val sum = if (one != null && two != null) one + two else null
    val total = agree(reported, sum, label)
    if (total == null) return Split(null, one, two)
    if (total > maxCount || (one != null && one > total) || (two != null && two > total)) invalidNative("conflicting_$label")
    if (total.signum() == 0) return Split(zero, zero, zero)
    return Split(total, one ?: two?.let { total - it }, two ?: one?.let { total - it })
}

private fun List<JsonNode>.count(key: String): BigDecimal? = fold(null) { known, section ->
    agree(known, section.count(key), key)
}

private fun List<JsonNode>.requireUnused(vararg keys: String) {
    for (key in keys) if ((count(key) ?: zero).signum() > 0) invalidNative("unsupported_$key")
}

private fun details(usage: JsonNode, direction: String): List<JsonNode> =
    listOfNotNull(usage.section("${direction}_tokens_details"), usage.section("${direction}_token_details")).also {
        it.requireUnused("image_tokens", "video_tokens")
    }

private fun byModality(usage: JsonNode, direction: String, fields: List<JsonNode>): Split =
    split(usage.count("${direction}_tokens"), fields.count("text_tokens"), fields.count("audio_tokens"), "${direction}_tokens")

private fun difference(total: BigDecimal?, part: BigDecimal?): BigDecimal? =
    if (total == null || part == null) null else (total - part).also { if (it.signum() < 0) invalidNative("conflicting_cache_counts") }

private fun pairedRates(parts: Split, firstKey: String, secondKey: String, combined: String, rates: Map<String, BigDecimal>): List<NativeQuantity>? {
    val total = parts.total ?: return null
    if (total.signum() == 0) return emptyList()
    if (parts.first != null && parts.second != null) return listOf(NativeQuantity(firstKey, parts.first), NativeQuantity(secondKey, parts.second))
    val firstRate = rates[firstKey] ?: return null
    val secondRate = rates[secondKey] ?: return null
    if (firstRate.compareTo(secondRate) != 0) return null
    return listOf(NativeQuantity(combined, total, listOf(firstKey, secondKey)))
}

private data class InputParts(val modalities: Split, val hits: Split, val misses: Split)

private fun inputParts(input: Split, cached: Split): InputParts {
    val total = input.total
    val minimumText = input.first ?: cached.first ?: zero
    val minimumAudio = input.second ?: cached.second ?: zero
    if (total != null && minimumText + minimumAudio > total) invalidNative("conflicting_cache_counts")
    // A known cache count is also a lower bound for its modality's input. At the bound the other
    // modality cannot consume additional tokens, even when the provider omitted its zero.
    val modalities = if (minimumText + minimumAudio == total) split(total, minimumText, minimumAudio, "input_tokens") else input
    val uncachedTotal = difference(total, cached.total)
    fun cachePart(amount: BigDecimal?, part: BigDecimal?): BigDecimal? {
        difference(amount, part)
        val certain = when {
            amount?.signum() == 0 -> zero
            uncachedTotal?.signum() == 0 -> amount
            else -> null
        }
        return agree(part, certain, "cache_counts")
    }
    val hits = split(cached.total, cachePart(modalities.first, cached.first), cachePart(modalities.second, cached.second), "cached_tokens")
    val misses = split(difference(total, hits.total), difference(modalities.first, hits.first),
        difference(modalities.second, hits.second), "uncached_tokens")

    return InputParts(modalities, hits, misses)
}

private fun inputQuantities(parts: InputParts, rates: Map<String, BigDecimal>): List<NativeQuantity> {
    val (modalities, hits, misses) = parts
    val total = modalities.total ?: invalidNative("missing_input_tokens")
    // A card can charge one rate across cache status for a modality, or one rate across modalities
    // for a cache status. Try these two exact partitions without inventing the unknown breakdown.
    val text = pairedRates(split(modalities.first, misses.first, hits.first, "text_input"),
        "textInput", "cachedTextInput", "allTextInput", rates)
    val audio = pairedRates(split(modalities.second, misses.second, hits.second, "audio_input"),
        "audioInput", "cachedAudioInput", "allAudioInput", rates)
    if (text != null && audio != null) return text + audio
    val ordinary = pairedRates(misses, "textInput", "audioInput", "uncachedInput", rates)
    val reused = pairedRates(hits, "cachedTextInput", "cachedAudioInput", "cachedInput", rates)
    if (ordinary != null && reused != null) return ordinary + reused

    val keys = listOf("textInput", "audioInput", "cachedTextInput", "cachedAudioInput")
    val rate = rates[keys.first()]
    if (rate != null && keys.all { rates[it]?.compareTo(rate) == 0 }) return listOf(NativeQuantity("allInput", total, keys))
    invalidNative("missing_input_or_cache_breakdown")
}

private data class Modalities(val input: InputParts, val output: Split)

private fun modalities(usage: JsonNode): Modalities {
    val inputFields = details(usage, "input")
    val outputFields = details(usage, "output")
    outputFields.requireUnused("cached_tokens")
    outputFields.mapNotNull { it.section("cached_tokens_details") }.requireUnused("text_tokens", "audio_tokens", "image_tokens", "video_tokens")
    val input = byModality(usage, "input", inputFields)
    val output = byModality(usage, "output", outputFields)
    val total = split(usage.count("total_tokens"), input.total, output.total, "total_tokens")
    val inputSplit = split(total.first, input.first, input.second, "input_tokens")
    val outputSplit = split(total.second, output.first, output.second, "output_tokens")
    val cacheFields = inputFields.mapNotNull { it.section("cached_tokens_details") }
    cacheFields.requireUnused("image_tokens", "video_tokens")
    val totalCached = agree(usage.count("cached_tokens"), inputFields.count("cached_tokens"), "cached_tokens")
    val cached = split(totalCached, cacheFields.count("text_tokens"), cacheFields.count("audio_tokens"), "cached_tokens")
    return Modalities(inputParts(inputSplit, cached), outputSplit)
}

internal fun audioObservations(usage: JsonNode): Map<String, BigDecimal?> {
    val (input, output) = modalities(usage)
    return mapOf("audioInputTokens" to input.modalities.second, "cachedAudioInputTokens" to input.hits.second,
        "audioOutputTokens" to output.second)
}

internal fun realtimeQuantities(usage: JsonNode, rates: Map<String, BigDecimal>): List<NativeQuantity> {
    val (input, output) = modalities(usage)
    val lines = inputQuantities(input, rates).toMutableList()
    val textIncluded = usage.get("_textOutputIncludedInAudio")
    if (textIncluded != null && !textIncluded.isBoolean) invalidNative("invalid_output_billing_rule")
    val outputTotal = output.total ?: invalidNative("missing_output_breakdown")
    if (textIncluded?.booleanValue() == true && outputTotal.signum() > 0) {
        val audio = output.second ?: invalidNative("missing_output_breakdown")
        if (audio.signum() > 0) lines += NativeQuantity("audioOutput", audio)
        else lines += NativeQuantity("textOutput", output.first ?: invalidNative("missing_output_breakdown"))
    } else {
        lines += pairedRates(output, "textOutput", "audioOutput", "allOutput", rates) ?: invalidNative("missing_output_breakdown")
    }
    usage.section("plugins")?.section("search")?.let { search ->
        val count = search.count("count") ?: invalidNative("missing_search_count")
        if (count.signum() > 0) lines += NativeQuantity("searchCall", count)
    }
    return lines
}
