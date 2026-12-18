package org.zooway.protocol.provider.ark

import org.zooway.protocol.media.isMediaHttpUrl
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

internal object ArkImage {
    fun validate(request: ObjectNode, model: String) {
        val stream = request.get("stream")
        if (stream != null && (!stream.isBoolean || stream.booleanValue())) invalid("This Seedream model returns synchronous images")
        val layer = request.get("layer_decomposition")
        if (layer != null && !layer.isBoolean) invalid("Expected a boolean layer_decomposition")
        val layered = layer?.booleanValue() == true
        val prompt = request.get("prompt")
        val validPrompt = if (layered) prompt == null || prompt.isString
            else prompt?.isString == true && prompt.stringValue().isNotBlank()
        if (!validPrompt) invalid("Expected an image prompt")
        val images = request.get("image")
        val count = when {
            images == null -> 0
            images.isString && reference(images) -> 1
            images.isArray && images.size() in 1..10 && images.all(::reference) -> images.size()
            else -> invalid("Expected one to ten reference images")
        }
        if (layered && count != 1) invalid("Layer decomposition requires one source image")
        val options = request.get("layer_decomposition_options") ?: return
        if (!model.startsWith("doubao-seedream-5-5-") || !options.isObject) {
            invalid("Expected Seedream 5.5 layer decomposition options")
        }
        if (!layered) return
        val limit = options.get("max_images")
        if (limit != null && (!limit.isIntegralNumber || !limit.canConvertToInt() || limit.intValue() !in 2..100)) {
            invalid("max_images must be between 2 and 100, including the background")
        }
        if (options.get("text_recognition")?.isBoolean == false) invalid("Expected boolean text_recognition")
    }

    private fun reference(image: JsonNode): Boolean {
        if (!image.isString) return false
        val value = image.stringValue()
        if (!value.startsWith("data:", ignoreCase = true)) return value.isNotBlank() // Shared media validation checks HTTP(S).
        val separator = value.indexOf(';', startIndex = 11)
        return value.startsWith("data:image/") && separator in 12..24 &&
            value.substring(11, separator).all { it in 'a'..'z' || it in '0'..'9' || it in ".+-" } &&
            value.startsWith(";base64,", separator) && value.length > separator + 8
    }

    // Both selected models fail the whole layer request if a layer fails. OCR, labels, and boxes
    // belong to the public response. None of them establishes that another image was generated.
    fun resultCount(result: ObjectNode): Int? {
        val images = result.get("data") ?: return null
        if (!images.isArray || images.size() !in 1..100) return null
        for (image in images) {
            if (!image.isObject || image.hasNonNull("error")) return null
            val url = image.get("url")
            if (url?.isString == true && isMediaHttpUrl(url.stringValue())) continue
            val encoded = image.get("b64_json") ?: return null
            if (!encoded.isString || !isBase64(encoded.stringValue())) return null
        }
        return images.size()
    }

    fun hasExpectedCount(request: ObjectNode?, model: String, result: ObjectNode, count: Int?): Boolean {
        if (count == null) return false
        if (request?.get("layer_decomposition")?.booleanValue() == true) {
            val limit = if (model.startsWith("doubao-seedream-5-5-")) {
                request.path("layer_decomposition_options").path("max_images").asInt(30)
            } else 17 // Seedream 5.0 Flash returns the background and up to 16 layers.
            if (count > limit) return false
        }
        val reported = result.get("usage")?.get("generated_images")?.takeUnless { it.isNull } ?: return true
        return reported.isIntegralNumber && reported.canConvertToInt() && reported.intValue() == count
    }

    private fun isBase64(value: String): Boolean {
        val padding = when {
            value.endsWith("==") -> 2
            value.endsWith('=') -> 1
            else -> 0
        }
        val content = value.length - padding
        if (content == 0 || content % 4 == 1 || (padding > 0 && value.length % 4 != 0)) return false
        return (0 until content).all { i ->
            val c = value[i]
            c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '+' || c == '/'
        }
    }

    fun usage(request: ObjectNode?, result: ObjectNode?): ObjectNode? {
        if (result == null) return null
        val facts = JsonNodeFactory.instance.objectNode()
        facts.put("layer_decomposition", request?.get("layer_decomposition")?.booleanValue() == true)
        val raw = result.get("usage")
        if (raw != null && !raw.isNull && !raw.isObject) facts.put("_invalidMetering", true)
        for (name in listOf("generated_images", "input_images", "output_tokens", "total_tokens")) {
            val value = raw?.get(name)?.takeUnless { it.isNull } ?: continue
            if (value.isIntegralNumber && value.canConvertToLong() && value.longValue() >= 0) facts.put(name, value.longValue())
            else facts.put("_invalidMetering", true)
        }
        val images = result.get("data") ?: return facts
        if (!images.isArray || images.size() > 100) return facts.apply { put("_invalidMetering", true) }
        val generated = facts.get("generated_images")
        if (generated != null && generated.longValue() != images.size().toLong()) facts.put("_invalidMetering", true)
        val sizes = JsonNodeFactory.instance.arrayNode()
        for (image in images) {
            val size = image.get("size")?.takeUnless { it.isNull } ?: continue
            if (size.isString && validSize(size.stringValue())) sizes.add(size.stringValue())
            else facts.put("_invalidMetering", true)
        }
        if (!sizes.isEmpty && sizes.size() == images.size()) facts.set("output_sizes", sizes)
        return facts
    }

    private fun validSize(value: String): Boolean {
        if (value.length !in 3..21) return false
        val separator = value.indexOf('x')
        if (separator !in 1 until value.lastIndex) return false
        fun positive(side: String) = side.all { it in '0'..'9' } && (side.toIntOrNull() ?: 0) > 0
        return positive(value.substring(0, separator)) && positive(value.substring(separator + 1))
    }

    private fun invalid(message: String): Nothing = throw ResponseStatusException(HttpStatus.BAD_REQUEST, message)
}
