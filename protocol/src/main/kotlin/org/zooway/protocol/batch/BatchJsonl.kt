package org.zooway.protocol.batch

import org.zooway.common.tasks.BATCH_CHAT_PATH
import org.zooway.common.tasks.BatchJsonlLimits
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.channels.AsynchronousFileChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.HexFormat
import org.apache.commons.logging.impl.NoOpLog
import org.springframework.core.ResolvableType
import org.springframework.core.codec.AbstractCharSequenceDecoder
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.http.HttpStatus
import org.springframework.util.MimeTypeUtils
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

/** Decode strictly across Netty components without joining the record or advancing the DataBuffer. */
internal fun DataBuffer.decodeBatchUtf8(): String = readableByteBuffers().use { parts ->
    if (!parts.hasNext()) return ""
    val decoder = Charsets.UTF_8.newDecoder()
    var part = parts.next()
    if (!parts.hasNext()) return decoder.decode(part).toString()

    // UTF-8 emits at most one UTF-16 unit per byte. Only a split code point needs a copy.
    val text = CharBuffer.allocate(readableByteCount())
    val pending = ByteBuffer.allocate(4)
    fun decode(bytes: ByteBuffer, end: Boolean = false) {
        val result = decoder.decode(bytes, text, end)
        if (!result.isUnderflow) result.throwException()
    }

    while (true) {
        while (pending.position() > 0 && part.hasRemaining()) {
            decode(pending.put(part.get()).flip())
            pending.compact()
        }
        decode(part)
        if (part.hasRemaining()) pending.put(part)
        if (!parts.hasNext()) break
        part = parts.next()
    }
    decode(pending.flip(), end = true)
    decoder.flush(text)
    text.flip().toString()
}

/** Spring splits LF records across buffers, caps accumulated bytes and releases pooled input on cancellation. */
private class Utf8Lines(limit: Int) : AbstractCharSequenceDecoder<String>(listOf("\n"), true, MimeTypeUtils.ALL) {
    init {
        maxInMemorySize = limit
        // The framework's normal text decoder logs the decoded line at DEBUG, including prompts and model output.
        setLogger(NoOpLog())
    }
    override fun decodeInternal(dataBuffer: DataBuffer, charset: Charset): String {
        if (dataBuffer.readableByteCount() > maxInMemorySize) throw DataBufferLimitException("Batch record too large")
        return dataBuffer.decodeBatchUtf8()
    }
}

internal class BatchJsonl(private val mapper: ObjectMapper, private val limit: Int = BatchJsonlLimits.MAX_LINE_BYTES) {
    private val decoder = Utf8Lines(limit.also { require(it in 1..BatchJsonlLimits.MAX_FILE_BYTES) })
    private val reader = mapper.readerFor(ObjectNode::class.java).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
    private val buffers = DefaultDataBufferFactory.sharedInstance

    fun parse(json: String, status: HttpStatus): ObjectNode = try {
        reader.readValue<ObjectNode?>(json) ?: throw ResponseStatusException(status, "Expected a JSON object")
    } catch (_: JacksonException) {
        throw ResponseStatusException(status, "Invalid JSON object")
    }

    private fun lines(body: Flux<DataBuffer>, status: HttpStatus): Flux<String> = decoder.decode(
        body.publishOn(Schedulers.boundedElastic(), 1), ResolvableType.forClass(String::class.java), null, emptyMap()
    ).onErrorMap(CharacterCodingException::class.java) { ResponseStatusException(status, "Invalid UTF-8 in Batch file") }
        .onErrorMap(DataBufferLimitException::class.java) {
            ResponseStatusException(if (status == HttpStatus.BAD_REQUEST) HttpStatus.CONTENT_TOO_LARGE else status, "Batch record too large")
        }.doOnDiscard(DataBuffer::class.java, DataBufferUtils::release)

    fun prepare(body: Flux<DataBuffer>, file: Path, publicModel: String, outboundModel: String,
                manifest: BatchFileEvidence? = null, outputLimit: (ObjectNode) -> Long? = { null },
                provider: BatchProviderAdapter = StandardBatchAdapter, validate: (ObjectNode) -> Unit): Mono<Void> = Mono.defer {
        val ids = HashSet<Any>()
        val digest = MessageDigest.getInstance("SHA-256")
        var consumed = 0L
        var produced = 0L
        val limited = body.map { part ->
            consumed += part.readableByteCount()
            if (consumed > BatchJsonlLimits.MAX_FILE_BYTES) {
                DataBufferUtils.release(part)
                throw ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "Batch file too large")
            }
            part
        }
        val records = lines(limited, HttpStatus.BAD_REQUEST).map { line ->
            val row = parse(line, HttpStatus.BAD_REQUEST)
            val id = row.get("custom_id")?.takeIf { it.isString }?.stringValue()
            val request = row.get("body") as? ObjectNode
            fun invalid(message: String): Nothing = throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Batch line ${ids.size + 1}: $message")
            if (id.isNullOrBlank()) invalid("missing custom_id")
            // Retain short identifiers verbatim. Large identifiers cost one digest regardless of their input size.
            val key: Any = if (id.length <= 64) id else BigInteger(1, digest.digest(id.toByteArray(Charsets.UTF_8)))
            if (key in ids) invalid("duplicate custom_id")
            if (row.path("method").asString("") != "POST" || row.path("url").asString("") != BATCH_CHAT_PATH) invalid("expected POST $BATCH_CHAT_PATH")
            if (request == null || request.get("model")?.takeIf { it.isString }?.stringValue() != publicModel) invalid("unexpected model")
            val stream = request.get("stream")
            if (stream != null && (!stream.isBoolean || stream.booleanValue())) invalid("stream must be false or absent")
            provider.rowError(request)?.let { invalid(it) }
            try { validate(request) } catch (_: ResponseStatusException) { invalid("invalid chat parameters") }
            request.put("model", outboundModel)
            ids.add(key)
            val output = if (manifest == null) null else outputLimit(request)
            val encoded = encodedLine(row)
            manifest?.row(id, request, encoded, output, mapper)
            if (encoded.readableByteCount() - 1 > limit) throw ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "Rewritten Batch record too large")
            produced += encoded.readableByteCount()
            if (produced > BatchJsonlLimits.MAX_FILE_BYTES) throw ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "Rewritten Batch file too large")
            encoded
        }.switchIfEmpty(Flux.error { ResponseStatusException(HttpStatus.BAD_REQUEST, "Batch file is empty") })
        // The Path overload subscribes internally. Owning the channel keeps the incoming body on the
        // same subscription, so a disconnect cancels it and closes the writer before the file is deleted.
        Mono.using(
            { AsynchronousFileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING) },
            { channel -> DataBufferUtils.write(records, channel).doOnNext(DataBufferUtils::release).then() },
            AsynchronousFileChannel::close,
        )
    }

    fun download(body: Flux<DataBuffer>, publicModel: String): Flux<DataBuffer> = lines(body, HttpStatus.BAD_GATEWAY).map { line ->
        val row = parse(line, HttpStatus.BAD_GATEWAY)
        val input = if (row.path("method").asString("") == "POST" && row.path("url").asString("") == BATCH_CHAT_PATH) row.get("body") as? ObjectNode else null
        val output = row.get("response")?.get("body") as? ObjectNode
        if (input?.has("model") == true) input.put("model", publicModel)
        if (output?.has("model") == true) output.put("model", publicModel)
        encodedLine(row)
    }

    fun usage(body: Flux<DataBuffer>, reconcile: (ObjectNode?) -> ObjectNode): Flux<DataBuffer> = Flux.defer {
        val digest = MessageDigest.getInstance("SHA-256")
        lines(body, HttpStatus.BAD_GATEWAY).map { encodedLine(usageRow(parse(it, HttpStatus.BAD_GATEWAY), digest, reconcile)) }
    }

    private fun usageRow(row: ObjectNode, digest: MessageDigest, reconcile: (ObjectNode?) -> ObjectNode): ObjectNode {
        val id = row.get("custom_id")?.takeIf { it.isString }?.stringValue()?.takeIf(String::isNotBlank)
            ?: throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "Batch result has no custom_id")
        val result = row.get("response")
        val item = result?.get("body") as? ObjectNode
        val code = result?.get("status_code")?.takeIf { it.isIntegralNumber && it.canConvertToInt() && it.intValue() in 100..599 }?.intValue()
        val error = row.hasNonNull("error") || item?.hasNonNull("error") == true
        val summary = mapper.createObjectNode().put("customIdHash", HexFormat.of().formatHex(digest.digest(id.toByteArray(Charsets.UTF_8))))
            .put("failed", error || (code != null && code !in 200..299)).put("statusCode", code.takeUnless { error && it in 200..299 })
        if (id.codePointCount(0, id.length) <= 256) summary.put("customId", id)
        summary.set("reconciliation", reconcile(item?.get("usage") as? ObjectNode))
        item?.get("id")?.takeIf { it.isString }?.stringValue()?.takeIf { it.isNotBlank() && it.length <= 256 }?.let { summary.put("providerResponseId", it) }
        return summary
    }

    private fun encodedLine(node: ObjectNode): DataBuffer {
        val bytes = mapper.writeValueAsBytes(node)
        return buffers.allocateBuffer(bytes.size + 1).write(bytes).write(10.toByte())
    }
}
