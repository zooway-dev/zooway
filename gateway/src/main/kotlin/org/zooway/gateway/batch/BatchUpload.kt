package org.zooway.gateway.batch

import org.zooway.common.config.DelegationSettings
import org.zooway.common.files.UploadWorkFiles
import org.zooway.common.tasks.BatchJsonlLimits
import org.zooway.gateway.observability.GatewayArchive
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.codec.multipart.FilePart
import org.springframework.http.codec.multipart.FormFieldPart
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

@Component
internal class BatchUpload(mapper: ObjectMapper,
                           delegation: DelegationSettings) {
    private val lineLimit = delegation.maxBatchLineBytes

    private val reader = mapper.readerFor(ObjectNode::class.java).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    fun <T : Any> read(exchange: ServerWebExchange, send: (String, String, Flux<DataBuffer>) -> Mono<T>): Mono<T> {
        if (!MediaType.MULTIPART_FORM_DATA.isCompatibleWith(exchange.request.headers.contentType))
            throw ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Expected a multipart file and purpose=batch")
        return exchange.multipartData.flatMap { fields ->
            val file = fields["file"]?.singleOrNull() as? FilePart
            val purpose = fields["purpose"]?.singleOrNull() as? FormFieldPart
            if (file == null || purpose?.value() != "batch" || fields.size != 2)
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected one file and purpose=batch")
            // A FilePart may expose a single-use buffer. Spool it once for independent prefix inspection and forwarding.
            Mono.usingWhen(
                Mono.fromCallable { UploadWorkFiles.create("gateway-batch-", ".jsonl") }.subscribeOn(Schedulers.boundedElastic()),
                { path -> upload(path, file, GatewayArchive.from(exchange), send) },
                { path -> Mono.fromRunnable<Void> { Files.deleteIfExists(path) }.subscribeOn(Schedulers.boundedElastic()) },
            )
        }
    }

    private fun <T : Any> upload(path: Path, file: FilePart, archive: GatewayArchive?, send: (String, String, Flux<DataBuffer>) -> Mono<T>): Mono<T> {
        val filename = file.filename().substringAfterLast('/').substringAfterLast('\\')
        if (filename.isBlank() || filename.any(Char::isISOControl) || filename.toByteArray().size > 255)
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid file name")
        val spool = if (archive == null) file.transferTo(path) else
            DataBufferUtils.write(archive.captureFile(file.content(), filename, file.headers().contentType?.toString()?.substringBefore(';')), path)
        return spool.then(Mono.fromCallable { publicModel(path) }.subscribeOn(Schedulers.boundedElastic())).flatMap { model ->
            send(model, filename, DataBufferUtils.read(path, DefaultDataBufferFactory.sharedInstance, 64 * 1024))
        }
    }

    private fun publicModel(path: Path): String {
        if (Files.size(path) > BatchJsonlLimits.MAX_FILE_BYTES) throw ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "Batch file exceeds 100 MiB")
        val first = ByteArrayOutputStream()
        Files.newInputStream(path).use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                val lf = (0 until read).firstOrNull { buffer[it] == 10.toByte() }
                val count = lf ?: read
                if (count > lineLimit - first.size()) throw ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "Batch input line is too large")
                first.write(buffer, 0, count)
                if (lf != null) break
            }
        }
        val row = try { reader.readValue<ObjectNode?>(first.toByteArray()) } catch (_: JacksonException) { null }
        return row?.path("body")?.get("model")?.takeIf { it.isString && it.stringValue().isNotBlank() }?.stringValue()
            ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "The first JSONL row must contain body.model")
    }
}
