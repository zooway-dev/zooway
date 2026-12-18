package org.zooway.protocol.provider.ark

import org.zooway.protocol.media.MediaTaskFields
import org.zooway.protocol.media.isMediaHttpUrl
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.node.ObjectNode

internal object ArkVideo : MediaTaskFields {
    override fun id(result: ObjectNode): String? = result.get("id")?.takeIf { it.isString }?.stringValue()
    override fun replaceId(result: ObjectNode, id: String) { result.put("id", id) }
    fun nativeStatus(result: ObjectNode?) = result?.get("status")?.takeIf { it.isString }?.stringValue()?.takeIf(statuses::containsKey)
    override fun status(result: ObjectNode?, missing: Boolean) = if (missing) "UNKNOWN" else statuses[nativeStatus(result)]
    override fun validatePoll(result: ObjectNode) {
        if (nativeStatus(result) == null) throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "Invalid video task status from provider")
    }

    fun resultCount(result: ObjectNode): Int? = result.path("content").get("video_url")
        ?.takeIf { it.isString && isMediaHttpUrl(it.stringValue()) }?.let { 1 }

    private val failedStatuses = setOf("failed", "expired", "cancelled")
    override val failedTask: (ObjectNode) -> Boolean = { json ->
        json.path("id").isString && json.path("status").asString("") in failedStatuses
    }

    override fun pollError(receipt: ObjectNode?): String? =
        if (receipt?.path("taskStatus")?.asString("") == "SUCCEEDED" && !receipt.hasNonNull("resultCount"))
            "Video result has no usable URL" else null

    val statuses = mapOf("queued" to "PENDING", "running" to "RUNNING", "succeeded" to "SUCCEEDED",
        "failed" to "FAILED", "cancelled" to "CANCELED", "expired" to "FAILED")

    fun validate(body: ObjectNode) {
        fun invalid(message: String): Nothing = throw ResponseStatusException(HttpStatus.BAD_REQUEST, message)
        if (body.hasNonNull("callback_url")) invalid("Use the gateway task endpoint to query progress")
        body.get("service_tier")?.let { if (!it.isString || it.stringValue() != "default") invalid("Seedance Flash supports the default service tier") }
        body.get("resolution")?.let { if (!it.isString || it.stringValue() !in setOf("480p", "720p")) invalid("Expected 480p or 720p video") }
        body.get("duration")?.let {
            if (!it.isIntegralNumber || !it.canConvertToInt() || (it.intValue() != -1 && it.intValue() !in 4..30)) {
                invalid("Expected a duration of 4 to 30 seconds or -1 for automatic selection")
            }
        }
        if (body.path("draft").let { !it.isMissingNode && (!it.isBoolean || it.booleanValue()) } || body.hasNonNull("draft_task_id")) {
            invalid("Seedance Flash does not support draft tasks")
        }
        val content = body.path("content")
        if (!content.isArray || content.isEmpty) invalid("Expected non-empty video content")
        for (part in content) when (val type = part.path("type").asString("")) {
            "text" -> if (part.get("text")?.takeIf { it.isString }?.stringValue().isNullOrBlank()) invalid("Expected text content")
            "image_url", "video_url", "audio_url" -> if (part.path(type).get("url")?.takeIf { it.isString }?.stringValue().isNullOrBlank()) {
                invalid("Expected a media URL")
            }
            else -> invalid("Unsupported video content type")
        }
    }

    fun usage(result: ObjectNode?, inputVideo: Boolean?): ObjectNode? {
        val raw = result?.get("usage")?.takeUnless { it.isNull } ?: return null
        val kept = result.objectNode()
        if (!raw.isObject) return kept.put("_invalidMetering", true)
        fun count(source: tools.jackson.databind.JsonNode, name: String, destination: ObjectNode) {
            val value = source.get(name)?.takeUnless { it.isNull } ?: return
            if (value.isIntegralNumber && value.canConvertToLong() && value.longValue() >= 0) destination.put(name, value.longValue())
            else kept.put("_invalidMetering", true)
        }
        count(raw, "completion_tokens", kept)
        count(raw, "total_tokens", kept)
        val tools = raw.get("tool_usage")?.takeUnless { it.isNull }
        if (tools != null) {
            if (!tools.isObject) kept.put("_invalidMetering", true) else {
                val calls = result.objectNode()
                count(tools, "web_search", calls)
                if (!calls.isEmpty) kept.set("tool_usage", calls)
            }
        }
        fun dimension(name: String, choices: Set<String>) {
            val value = result.get(name)?.takeUnless { it.isNull } ?: return
            if (value.isString && value.stringValue() in choices) kept.put(name, value.stringValue()) else kept.put("_invalidMetering", true)
        }
        dimension("resolution", setOf("480p", "720p"))
        dimension("service_tier", setOf("default"))
        inputVideo?.let { kept.put("has_input_video", it) }
        return kept
    }
}

internal fun hasArkInputVideo(body: ObjectNode): Boolean = body.path("content").any { it.path("type").asString("") == "video_url" }
internal fun requestsArkWebSearch(body: ObjectNode): Boolean = body.path("tools").any { it.path("type").asString("") == "web_search" }
