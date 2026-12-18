package org.zooway.gateway.batch

import org.zooway.common.tasks.BATCH_CHAT_PATH
import org.zooway.common.tasks.BatchResource
import org.zooway.common.tasks.batchWindowHours
import org.zooway.gateway.access.ManagedAccess
import org.zooway.gateway.config.GatewaySettings
import org.zooway.gateway.routing.GatewayModels
import org.zooway.gateway.tasks.TaskSubmissions
import org.zooway.gateway.tasks.TaskResourceIndex
import java.util.UUID
import java.util.concurrent.TimeoutException
import org.slf4j.LoggerFactory
import org.springframework.core.codec.DecodingException
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.http.codec.ServerCodecConfigurer
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.exc.JsonNodeException
import tools.jackson.databind.node.ObjectNode

@Component
internal class BatchGateway(
    private val index: TaskResourceIndex, private val resources: BatchResources, private val transport: BatchTransport, private val tasks: TaskSubmissions,
    private val uploads: BatchUpload, private val models: GatewayModels, private val accounts: ManagedAccess,
    private val mapper: ObjectMapper, private val codecs: ServerCodecConfigurer,
    gateway: GatewaySettings
) {
    private val timeout = gateway.requestTimeout

    private val log = LoggerFactory.getLogger(javaClass)

    fun upload(exchange: ServerWebExchange): Mono<Void> = handle(exchange) { owner, deadline ->
        uploads.read(exchange) { name, filename, bytes ->
            uploadEndpoint(exchange, owner, name).flatMap { id -> resources.upload(owner, id, name, deadline, filename, bytes) }
        }.flatMap { write(exchange, it) }
    }

    private fun uploadEndpoint(exchange: ServerWebExchange, owner: String, model: String): Mono<String> =
        endpoints(exchange, model).flatMap { (candidates, _) ->
            if (candidates.isEmpty()) throw ResponseStatusException(HttpStatus.NOT_FOUND, "Model is unavailable for batch inference")
            index.batchEndpoints(owner, model).map { open ->
                candidates.firstOrNull(open::contains) ?: throw ResponseStatusException(HttpStatus.FORBIDDEN, "No Batch endpoint is open to this team")
            }
        }

    fun create(exchange: ServerWebExchange): Mono<Void> = handle(exchange) { owner, deadline ->
        if (!MediaType.APPLICATION_JSON.isCompatibleWith(exchange.request.headers.contentType))
            throw ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Expected a JSON batch request")
        ServerRequest.create(exchange, codecs.readers).bodyToMono(ObjectNode::class.java)
            .switchIfEmpty(Mono.error { badInput("Expected a JSON batch request") })
            .flatMap { request -> create(owner, exchange, request, deadline) }.flatMap { write(exchange, it) }
    }

    private fun create(owner: String, exchange: ServerWebExchange, request: ObjectNode, deadline: Long): Mono<BatchMetadata> {
        if (batchWindowHours(request.get("completion_window")?.asString()) == null)
            throw badInput("Expected completion_window between 12h and 7d")
        val id = request.get("input_file_id")?.takeIf { it.isString }?.stringValue()?.takeIf(String::isNotBlank)
            ?: throw badInput("Expected input_file_id")
        val endpoint = request.get("endpoint")?.takeUnless { it.isNull }?.let {
            if (!it.isString) throw JsonNodeException.from(it, "Expected a string batch endpoint")
            it.stringValue()
        }
        if (endpoint != BATCH_CHAT_PATH) throw badInput("Unsupported batch endpoint")
        return index.get(owner, "file", id,withFileTokenBound=true).flatMap { file ->
            if (file.purpose() != "batch") throw badInput("Expected a batch input file")
            endpoints(exchange, file.publicModel()).flatMap { (allowed, keyId) ->
                if (file.endpointId() !in allowed) throw ResponseStatusException(HttpStatus.FORBIDDEN, "The input endpoint is outside the allowed pool")
                tasks.submit(owner, file.endpointId(), file.publicModel(), "openai-batch", file.id(),
                    request, keyId, file.fileTokenBound()) { _, _ ->
                    resources.create(owner, file, request, deadline)
                }
            }
        }
    }

    private fun endpoints(exchange: ServerWebExchange, name: String): Mono<Pair<List<String>, UUID>> {
        val missing = ResponseStatusException(HttpStatus.NOT_FOUND, "Model is unavailable for batch inference")
        fun published() = models.byName[name] ?: throw missing
        return accounts.authorize(exchange.request.headers, name, "openai-batch").map {
            it.candidates(published(), "openai-batch") to it.client.keyId()
        }
    }

    fun lookup(exchange: ServerWebExchange, kind: String, id: String, cancel: Boolean = false): Mono<Void> =
        handle(exchange) { owner, deadline ->
            index.get(owner, kind, id).flatMap { resources.lookup(owner, kind, it, deadline, cancel) }.flatMap { write(exchange, it) }
        }

    fun delete(exchange: ServerWebExchange, id: String): Mono<Void> = handle(exchange) { owner, deadline ->
        index.get(owner, "file", id).flatMap { resources.delete(owner, it, deadline) }.flatMap { write(exchange, it) }
    }

    fun content(exchange: ServerWebExchange, id: String): Mono<Void> = handle(exchange) { owner, deadline ->
        index.get(owner, "file", id).flatMap { file ->
            transport.exchange(file.endpointId(), HttpMethod.GET, "/files/${file.upstreamId()}/content", file.publicModel(), deadline) { upstream ->
                exchange.response.statusCode = upstream.statusCode()
                val headers = upstream.headers().asHttpHeaders()
                for (name in listOf(HttpHeaders.CONTENT_TYPE, HttpHeaders.CONTENT_DISPOSITION, HttpHeaders.RETRY_AFTER))
                    headers.getFirst(name)?.let { exchange.response.headers.set(name, it) }
                exchange.response.writeWith(upstream.bodyToFlux(DataBuffer::class.java))
            }
        }
    }

    fun list(exchange: ServerWebExchange, kind: String): Mono<Void> = handle(exchange) { owner, deadline ->
        val query = exchange.request.queryParams
        val limit = (query.getFirst("limit") ?: "20").toIntOrNull()?.takeIf { it in 1..100 }
            ?: throw badInput("limit must be between 1 and 100")
        val order = query.getFirst("order") ?: "desc"
        if (order != "asc" && order != "desc") throw badInput("order must be asc or desc")
        val purpose = if (kind == "file") query.getFirst("purpose") else null
        index.list(owner, kind, query.getFirst("after"), limit + 1, order == "asc", purpose).flatMap { records ->
            page(owner, kind, records, limit, deadline)
        }.flatMap { write(exchange, BatchMetadata(it, HttpStatus.OK)) }
    }

    private fun page(owner: String, kind: String, records: List<BatchResource>, limit: Int, deadline: Long): Mono<ObjectNode> {
        val page = records.take(limit)
        // The shared vendor credential can see other teams' files. Fetch only IDs from this owner's index.
        return Flux.fromIterable(page).flatMapSequential({ resources.lookup(owner, kind, it, deadline).map(BatchMetadata::json) }, 4, 1)
            .collectList().map { details -> mapper.createObjectNode().apply {
                put("object", "list")
                put("first_id", page.firstOrNull()?.id())
                put("last_id", page.lastOrNull()?.id())
                put("has_more", records.size > limit)
                putArray("data").addAll(details)
            } }
    }

    private fun handle(exchange: ServerWebExchange, action: (String, Long) -> Mono<Void>): Mono<Void> = Mono.defer {
        exchange.response.headers.cacheControl = "no-store"
        val deadline = System.currentTimeMillis() + timeout.toMillis()
        val owner = accounts.owner()
        owner.flatMap { action(it, deadline) }.timeout(timeout)
    }.onErrorResume(Exception::class.java) { error -> failure(exchange, error) }

    private fun failure(exchange: ServerWebExchange, error: Exception): Mono<Void> {
        if (exchange.response.isCommitted) return Mono.error(error)
        if (error is BatchUpstreamError) {
            error.retryAfter?.let { exchange.response.headers.set(HttpHeaders.RETRY_AFTER, it) }
            return writeBytes(exchange, error.status, error.contentType, error.bytes)
        }
        val known = when (error) {
            is DataBufferLimitException -> ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "Batch request exceeds the size limit")
            is DecodingException -> badInput("Invalid batch request")
            is TimeoutException -> ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Batch request deadline reached")
            is ResponseStatusException -> error
            else -> {
                log.error("Batch request failed ({})", error.javaClass.simpleName)
                ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Batch request failed")
            }
        }
        val type = when (known.statusCode.value()) {
            401 -> "authentication_error"
            403 -> "permission_error"
            else -> if (known.statusCode.is4xxClientError) "invalid_request_error" else "server_error"
        }
        val body = mapper.createObjectNode()
        body.putObject("error").put("type", type).put("message", known.reason ?: "Request failed")
        return write(exchange, BatchMetadata(body, known.statusCode))
    }

    private fun write(exchange: ServerWebExchange, metadata: BatchMetadata) =
        writeBytes(exchange, metadata.status, MediaType.APPLICATION_JSON, mapper.writeValueAsBytes(metadata.json))

    private fun writeBytes(exchange: ServerWebExchange, status: HttpStatusCode, type: MediaType?, bytes: ByteArray): Mono<Void> {
        exchange.response.statusCode = status
        exchange.response.headers.contentType = type
        return exchange.response.writeWith(Mono.just(exchange.response.bufferFactory().wrap(bytes)))
    }

    private fun badInput(reason: String) = ResponseStatusException(HttpStatus.BAD_REQUEST, reason)
}
