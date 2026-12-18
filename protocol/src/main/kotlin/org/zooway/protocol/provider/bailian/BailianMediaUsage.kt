package org.zooway.protocol.provider.bailian

import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

// Restrict evidence to documented dimensions. Signed media URLs, original prompts and arbitrary
// vendor extensions are available only in the response returned to the task owner.
private val counts = setOf("image_count", "input_image_count", "output_image_count", "video_count", "width", "height", "output_width", "output_height")
private val quantities = setOf("duration", "input_video_duration", "output_video_duration", "fps", "input_seconds", "output_seconds", "total_seconds")
private val dimensions = setOf("input_image_type", "output_image_type", "size", "ratio", "SR", "resolution", "reference_type", "mode")
private val numericDimensions = setOf("size", "ratio", "SR", "resolution")

internal fun bailianMediaUsage(raw: JsonNode?): ObjectNode? {
    if (raw == null || raw.isNull) return null
    val usage = JsonNodeFactory.instance.objectNode()
    if (!raw.isObject) return usage.put("_invalidMetering", true)
    for ((name, value) in raw.properties()) {
        if (value.isNull) continue // A later receipt can supply an absent measurement.
        val valid = when (name) {
            in counts -> value.isIntegralNumber && value.canConvertToLong() && value.longValue() >= 0
            in quantities -> value.isNumber && value.decimalValue().signum() >= 0
            "audio" -> value.isBoolean
            in dimensions -> (value.isString && validDimension(name, value.stringValue())) ||
                (name in numericDimensions && value.isNumber && value.decimalValue().signum() >= 0)
            else -> continue
        }
        if (valid) usage.set(name, value) else usage.put("_invalidMetering", true)
    }
    return usage.takeUnless { it.isEmpty }
}

private fun validDimension(name: String, value: String): Boolean = when (name) {
    "input_image_type" -> value in setOf("qima_input_1k", "qima_input_2k")
    "output_image_type" -> value in setOf("qima_output_1k", "qima_output_2k", "qima_output_4k")
    "reference_type" -> value in setOf("video", "image", "audio", "text")
    "mode" -> value in setOf("std", "pro", "4k")
    else -> value.length in 1..24 && value.any { it in '0'..'9' } && value.all { it in '0'..'9' || it in "x*:.PpKk" }
}

internal fun bailianImageCount(result: ObjectNode): Int? = result.path("output").get("choices")?.takeIf { it.isArray }?.sumOf { choice ->
    choice.path("message").path("content").count { it.path("image").isString }
}

internal fun bailianVideoCount(result: ObjectNode): Int? = if (result.path("output").path("video_url").isString) 1 else null
