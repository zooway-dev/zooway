package org.zooway.gateway.inference

import java.nio.file.Path
import org.springframework.core.ResolvableType
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.http.HttpStatus
import org.springframework.http.codec.multipart.DefaultPartHttpMessageReader
import org.springframework.http.codec.multipart.FilePart
import org.springframework.http.codec.multipart.FormFieldPart
import org.springframework.http.codec.multipart.MultipartHttpMessageReader
import org.springframework.http.codec.multipart.Part
import org.springframework.util.MultiValueMap
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.util.Base64

private const val MAX_AUDIO = 25 * 1024 * 1024
internal fun audioMultipart(directory: Path) = MultipartHttpMessageReader(DefaultPartHttpMessageReader().apply {
    setFileStorageDirectory(directory)
    setMaxParts(8)
    setMaxDiskUsagePerPart(MAX_AUDIO.toLong())
})
private val multipartType = ResolvableType.forClassWithGenerics(MultiValueMap::class.java, String::class.java, Part::class.java)

internal fun audioUpload(exchange: ServerWebExchange, mapper: ObjectMapper, multipart: MultipartHttpMessageReader): Mono<ObjectNode> {
    val parts = multipart.readMono(multipartType, exchange.request, emptyMap())
    // Release the reader's temporary files after copying the single bounded recording.
    return Mono.usingWhen(parts, { form ->
        val file = form["file"]?.singleOrNull() as? FilePart ?: invalidAudio("Expected one file")
        val body = mapper.createObjectNode()
        for ((name, values) in form) {
            if (name == "file") continue
            val value = (values.singleOrNull() as? FormFieldPart)?.value() ?: invalidAudio("Expected a single audio form field")
            if (name == "input_audio") invalidAudio("Audio was supplied twice")
            body.put(name, value)
        }
        val extension = file.filename().substringAfterLast('.', "").lowercase()
        DataBufferUtils.join(file.content(), MAX_AUDIO).switchIfEmpty(Mono.error { ResponseStatusException(HttpStatus.BAD_REQUEST, "Empty audio") })
            .map { buffer ->
                val bytes = try { ByteArray(buffer.readableByteCount()).also(buffer::read) } finally { DataBufferUtils.release(buffer) }
                body.putObject("input_audio").put("format", extension).put("data", Base64.getEncoder().encodeToString(bytes))
                body
            }
    }, { form -> Flux.fromIterable(form.values.flatten()).concatMap(Part::delete).then() })
        .onErrorMap(DataBufferLimitException::class.java) { ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "Audio exceeds 25 MiB") }
}

private fun invalidAudio(message: String): Nothing = throw ResponseStatusException(HttpStatus.BAD_REQUEST, message)
