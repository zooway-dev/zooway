package org.zooway.protocol.provider.bailian

import org.zooway.protocol.catalog.UpstreamEndpoint
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

// Qwen-Audio 3.1 charges text and audio input by modality with no separate cache category.
// The published context-cache model lists exclude these two models. Other DashScope models have different rules.
// https://help.aliyun.com/zh/model-studio/model-pricing
// https://help.aliyun.com/zh/model-studio/context-cache
private val qwenAudioModels = setOf("qwen-audio-3.1-realtime-plus", "qwen-audio-3.1-realtime-flash")

// Use the documented response.done structure only. An explicit null, empty or partial cache group is still evidence
// that the supplier tried to report a cache breakdown. Check the wire object before interpreting those fields.
// https://help.aliyun.com/zh/model-studio/qwen-audio-realtime-server-events
private fun completeWithoutCacheFields(raw: JsonNode, usage: ObjectNode): Boolean {
    if (raw.has("_invalidMetering")) return false
    val input = usage.get("input_tokens")?.longValue() ?: return false
    val output = usage.get("output_tokens")?.longValue() ?: return false
    val total = usage.get("total_tokens")?.longValue() ?: return false
    if (total - input != output || raw.hasNonNull("input_token_details") || raw.hasNonNull("output_token_details")) return false
    val inputDetails = raw.path("input_tokens_details")
    val outputDetails = raw.path("output_tokens_details")
    if (listOf(raw, inputDetails, outputDetails).any { it.has("cached_tokens") || it.has("cached_tokens_details") }) return false

    // copyCounts already verified every supplied non-null number. The native event can omit audio for a text-only turn.
    fun matches(details: JsonNode, expected: Long): Boolean {
        val text = details.get("text_tokens")?.takeUnless { it.isNull } ?: return false
        val audio = details.get("audio_tokens")
        return audio?.isNull != true && expected - text.longValue() == (audio?.longValue() ?: 0L)
    }
    return matches(inputDetails, input) && matches(outputDetails, output)
}

internal fun bailianRealtimeUsage(raw: JsonNode?, status: String, endpoint: UpstreamEndpoint): ObjectNode? {
    if (raw == null || raw.isNull) return null
    val usage = JsonNodeFactory.instance.objectNode()
    copyCounts(raw, usage, usage, "total_tokens", "input_tokens", "output_tokens", "cached_tokens")
    for (name in listOf("input_tokens_details", "output_tokens_details", "input_token_details", "output_token_details")) {
        val source = raw.get(name) ?: continue
        val details = JsonNodeFactory.instance.objectNode()
        val cached = JsonNodeFactory.instance.objectNode()
        copyCounts(source, details, usage, "text_tokens", "audio_tokens", "cached_tokens", "image_tokens", "video_tokens")
        copyCounts(source.get("cached_tokens_details"), cached, usage, "text_tokens", "audio_tokens", "image_tokens", "video_tokens")
        if (!cached.isEmpty) details.set("cached_tokens_details", cached)
        if (!details.isEmpty) usage.set(name, details)
    }
    val plugins = raw.get("plugins")
    if (plugins != null && !plugins.isObject) usage.put("_invalidMetering", true)
    val rawSearch = plugins?.get("search")
    val search = JsonNodeFactory.instance.objectNode()
    copyCounts(rawSearch, search, usage, "count")
    if (rawSearch != null && !rawSearch.isObject) usage.put("_invalidMetering", true)
    val strategy = rawSearch?.get("strategy")
    if (strategy != null) {
        if (strategy.isString && strategy.stringValue() == "agent") search.put("strategy", "agent")
        else usage.put("_invalidMetering", true)
    }
    // An empty search object means the invocation count is still unknown. Retain it for a later report.
    if (rawSearch != null) usage.putObject("plugins").set("search", search)
    if (usage.isEmpty) return null
    if (usage.has("_invalidMetering") || !endpoint.isBailian ||
        endpoint.outboundModel !in qwenAudioModels) return usage

    if (status == "completed" && completeWithoutCacheFields(raw, usage)) usage.put("cached_tokens", 0L)
    // These models bill accompanying text as part of their audio output. Keep the original counts for quotas and audit.
    val output = usage.get("output_tokens_details") ?: usage.get("output_token_details")
    val text = output?.get("text_tokens")?.longValue()
    val audio = output?.get("audio_tokens")?.longValue()
    val total = usage.get("output_tokens")?.longValue()
    if (total != 0L && text != 0L && audio != 0L && (total == null || total != text && total != audio)) {
        usage.put("_textOutputIncludedInAudio", true)
    }
    return usage
}

private fun copyCounts(raw: JsonNode?, result: ObjectNode, usage: ObjectNode, vararg names: String) {
    if (raw == null || raw.isNull) return
    if (!raw.isObject) {
        usage.put("_invalidMetering", true)
        return
    }
    for (name in names) {
        val number = raw.get(name) ?: continue
        if (number.isNull && name != "image_tokens" && name != "video_tokens") continue
        if (!number.isIntegralNumber || !number.canConvertToLong() || number.longValue() < 0) {
            usage.put("_invalidMetering", true)
        } else if (name == "image_tokens" || name == "video_tokens") {
            // An unpriced modality must not become the remainder inferred as text.
            if (number.longValue() != 0L) usage.put("_invalidMetering", true)
        } else result.put(name, number.longValue())
    }
}
