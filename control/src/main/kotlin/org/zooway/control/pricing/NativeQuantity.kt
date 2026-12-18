package org.zooway.control.pricing

import tools.jackson.databind.JsonNode
import java.math.BigDecimal

internal class NativeUsageIssue(val reason: String) : RuntimeException(null, null, false, false)
internal fun invalidNative(reason: String): Nothing = throw NativeUsageIssue(reason)

internal fun JsonNode.section(key: String): JsonNode? = get(key)?.takeUnless { it.isNull }?.also {
    if (!it.isObject) invalidNative("invalid_$key")
}

internal fun JsonNode.count(key: String): BigDecimal? = get(key)?.takeUnless { it.isNull }?.let {
    if (!it.isIntegralNumber || !it.canConvertToLong() || it.longValue() < 0) invalidNative("invalid_$key")
    BigDecimal.valueOf(it.longValue())
}

internal fun JsonNode.seconds(key: String): BigDecimal? = get(key)?.takeUnless { it.isNull }?.let {
    if (!it.isNumber || ((it.isDouble || it.isFloat) && !it.doubleValue().isFinite())) invalidNative("invalid_$key")
    val seconds = it.decimalValue()
    if (seconds.signum() < 0 || seconds > BigDecimal.valueOf(Long.MAX_VALUE)) invalidNative("invalid_$key")
    seconds
}

internal fun <T> agree(first: T?, second: T?, name: String): T? {
    if (first != null && second != null && first != second) invalidNative("conflicting_$name")
    return first ?: second
}

internal data class NativeQuantity(val key: String, val quantity: BigDecimal, val rateKeys: List<String> = listOf(key))

private val tokenRates = setOf("textInput", "audioInput", "textOutput", "audioOutput", "cachedTextInput", "cachedAudioInput")
private val arkTextRateKeys = setOf("flex", "fast", "scale").flatMap { tier ->
    listOf("cacheHit", "cacheMiss", "output", "cacheWrite", "cacheWrite1h").map { "$tier.$it" }
}.toSet()

internal fun nativeRateUnit(key: String): String? = when {
    key in tokenRates || key in arkTextRateKeys -> "PER_MILLION_TOKENS"
    key == "videoOutputTokens.withVideo" || key == "videoOutputTokens.withoutVideo" -> "PER_MILLION_TOKENS"
    key == "imageInput" || key == "imageOutput" -> "PER_IMAGE"
    key == "searchCall" || key == "inferenceCall" -> "PER_CALL"
    key == "rerankSearchUnit" -> "PER_SEARCH_UNIT"
    key == "speechCharacter" -> "PER_CHARACTER"
    key == "transcriptionSecond" -> "PER_SECOND"
    key == "videoInputImage" -> "PER_IMAGE"
    key == "videoSecond" -> "PER_SECOND"
    key.startsWith("videoSecond.") -> key.substringAfter('.').takeIf { videoTier(it) == it }?.let { "PER_SECOND" }
    key.startsWith("imageInput.") || key.startsWith("imageOutput.") -> key.substringAfter('.').takeIf(::validImageTier)?.let { "PER_IMAGE" }
    else -> null
}

internal fun validImageTier(value: String) = value.length in 1..64 && value.first().let { it in 'a'..'z' || it in '0'..'9' } &&
    value.all { it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-' }

internal fun videoTier(value: String): String? {
    val label = value.lowercase()
    val suffix = if (label.endsWith('k')) 'k' else 'p'
    val digits = label.removeSuffix(suffix.toString())
    if (digits.length !in 1..5 || digits.first() == '0' || digits.any { it !in '0'..'9' }) return null
    return "$digits$suffix"
}
