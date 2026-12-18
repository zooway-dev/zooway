package org.zooway.protocol.inference

import org.zooway.common.billing.measurement.MAX_AUDIO_BYTES
import org.zooway.common.catalog.InferenceApi
import java.util.Base64
import org.springframework.core.io.ByteArrayResource
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.client.MultipartBodyBuilder
import org.springframework.web.reactive.function.BodyInserters
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

private val fields = mapOf(
    InferenceApi.EMBEDDINGS to setOf("input", "encoding_format", "dimensions"),
    InferenceApi.RERANK to setOf("query", "documents", "top_n", "max_tokens_per_doc", "return_documents"),
    InferenceApi.SPEECH to setOf("input", "voice", "response_format", "instructions", "speed"),
    InferenceApi.TRANSCRIPTIONS to setOf("input_audio", "language", "prompt", "temperature", "response_format"),
    InferenceApi.TRANSLATIONS to setOf("input_audio", "prompt", "temperature", "response_format"),
)
private val formats = setOf("flac", "mp3", "mp4", "mpeg", "mpga", "m4a", "ogg", "wav", "webm")
private fun invalid(reason: String): Nothing = throw ResponseStatusException(HttpStatus.BAD_REQUEST, reason)
private fun String?.present() = !isNullOrBlank()
private fun JsonNode.text(name: String) = get(name)?.takeIf { it.isString }?.stringValue()

private fun JsonNode.tokenId() = isIntegralNumber && canConvertToInt() && intValue() >= 0

private fun embeddingInput(input: JsonNode): Boolean {
    if (input.isString) return input.stringValue().isNotBlank()
    if (!input.isArray || input.isEmpty) return false
    return when {
        input[0].isString -> input.all { it.isString && it.stringValue().isNotBlank() }
        input[0].isArray -> input.all { row -> row.isArray && !row.isEmpty && row.all { it.tokenId() } }
        else -> input.all { it.tokenId() }
    }
}

internal fun validateInference(api: InferenceApi, body: ObjectNode, publicModel: String) {
    if (body.text("model") != publicModel || body.propertyNames().any { it != "model" && it !in fields.getValue(api) })
        invalid("Unexpected model or field for this inference API")
    when (api) {
        InferenceApi.EMBEDDINGS -> {
            val input = body.path("input")
            if (!embeddingInput(input)) invalid("Expected text or token IDs for embeddings")
            val encoding = body.get("encoding_format")
            if (encoding != null && encoding.asString("") !in setOf("float", "base64")) invalid("Unsupported embedding encoding")
        }
        InferenceApi.RERANK -> {
            if (!body.text("query").present() || !body.path("documents").let { it.isArray && !it.isEmpty && it.all(JsonNode::isString) })
                invalid("Expected a query and text documents")
        }
        InferenceApi.SPEECH -> if (!body.text("input").present() || !body.text("voice").present())
            invalid("Expected speech input and a voice name")
        InferenceApi.TRANSCRIPTIONS, InferenceApi.TRANSLATIONS -> {
            val audio = body.path("input_audio")
            if (audio.text("format") !in formats || !audio.text("data").present() || audio.size() != 2)
                invalid("Expected inline audio with a supported format")
            if (body.get("response_format")?.asString("")?.let { it !in setOf("json", "verbose_json") } == true)
                invalid("Supported transcript formats are json and verbose_json")
        }
    }
}

internal fun audioBytes(audio: JsonNode): ByteArray {
    val data = audio.get("data")?.takeIf { it.isString }?.stringValue() ?: invalid("Expected inline audio")
    if (data.length > ((MAX_AUDIO_BYTES + 2) / 3) * 4)
        throw ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "Audio exceeds 25 MiB")
    val bytes = try { Base64.getDecoder().decode(data) }
        catch (_: IllegalArgumentException) { invalid("Invalid base64 audio") }
    if (bytes.isEmpty()) invalid("Expected nonempty audio")
    if (bytes.size > MAX_AUDIO_BYTES) throw ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "Audio exceeds 25 MiB")
    return bytes
}

internal fun WebClient.RequestBodySpec.inferenceBody(api: InferenceApi, body: ObjectNode, recording: ByteArray?): WebClient.RequestHeadersSpec<*> {
    if (!api.acceptsFile()) return contentType(MediaType.APPLICATION_JSON).bodyValue(body)
    val format = checkNotNull(body.path("input_audio").text("format"))
    val bytes = requireNotNull(recording)
    val file = object : ByteArrayResource(bytes) {
        override fun getFilename() = "audio.$format"
    }
    val parts = MultipartBodyBuilder()
    parts.part("file", file).contentType(MediaType.APPLICATION_OCTET_STREAM)
    for ((name, value) in body.properties()) {
        if (name == "input_audio") continue
        if (!value.isString && !value.isNumber) invalid("Expected scalar audio options")
        parts.part(name, value.asString())
    }
    return contentType(MediaType.MULTIPART_FORM_DATA).body(BodyInserters.fromMultipartData(parts.build()))
}

internal fun inferenceUsage(api: InferenceApi, body: ObjectNode, result: ObjectNode?): ObjectNode {
    val meter = body.objectNode().put("calls", 1)
    val usage = result?.get("usage")
    if (usage?.isObject == true) meter.set("reported", usage)
    when (api) {
        InferenceApi.RERANK -> result?.at("/meta/billed_units")?.takeIf { it.isObject }?.let { meter.set("billed_units", it) }
        InferenceApi.TRANSCRIPTIONS, InferenceApi.TRANSLATIONS -> result?.get("duration")?.let { meter.set("duration", it) }
        InferenceApi.SPEECH -> {
            val input = checkNotNull(body.text("input"))
            meter.put("input_characters", input.codePointCount(0, input.length))
        }
        else -> {}
    }
    return meter
}

internal fun checkInferenceResult(api: InferenceApi, body: ObjectNode?) {
    val valid = when (api) {
        InferenceApi.EMBEDDINGS -> body?.path("data")?.let { rows -> rows.isArray && !rows.isEmpty && rows.all { row ->
            row.path("embedding").let { it.isArray && !it.isEmpty || it.isString && it.stringValue().isNotEmpty() }
        } } == true
        InferenceApi.RERANK -> body?.path("results")?.let { rows -> rows.isArray && rows.all { row ->
            row.path("index").isIntegralNumber && row.path("relevance_score").isNumber
        } } == true
        InferenceApi.SPEECH -> true  // The bounded audio reader checked the media type and body.
        else -> body?.path("text")?.isString == true
    }
    if (!valid) throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "Invalid provider inference result")
}
