package org.zooway.gateway.batch

import org.zooway.common.tasks.BatchResource
import org.zooway.common.tasks.validBatchPathId
import org.zooway.gateway.tasks.TaskResourceIndex
import java.time.Duration
import org.slf4j.LoggerFactory
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

/** Vendor IDs stay bound to the endpoint chosen when the input file was uploaded. Only public IDs leave Gateway. */
@Component
internal class BatchResources(private val index: TaskResourceIndex, private val transport: BatchTransport, private val mapper: ObjectMapper) {
    private val log = LoggerFactory.getLogger(javaClass)
    fun upload(owner: String, endpoint: String, model: String, deadline: Long, filename: String,
               bytes: Flux<DataBuffer>): Mono<BatchMetadata> =
        transport.metadata(endpoint, HttpMethod.POST, "/files", model, deadline, bytes, filename).flatMap { reply ->
            index.save(owner, "file", endpoint, model, nativeId(reply.json, "id"), "batch").map { file ->
                publicFile(file, reply)
            }
        }

    fun create(owner: String, file: BatchResource, request: ObjectNode, deadline: Long): Mono<BatchMetadata> {
        request.put("input_file_id", file.upstreamId())
        val bytes = mapper.writeValueAsBytes(request)
        val body = Flux.defer<DataBuffer> { Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(bytes)) }
        return transport.metadata(file.endpointId(), HttpMethod.POST, "/batches", file.publicModel(), deadline, body).flatMap { reply ->
            if (nativeId(reply.json, "input_file_id") != file.upstreamId()) throw invalidMetadata()
            index.save(owner, "batch", file.endpointId(), file.publicModel(), nativeId(reply.json, "id"), "batch", file.id())
                .flatMap { job -> publicJob(owner, job, reply) }
        }.timeout(Duration.ofMillis(maxOf(1, deadline - System.currentTimeMillis()))).doOnError { error ->
            log.warn("batch_create_result_unavailable inputFileId={} endpointId={} cause={}", file.id(), file.endpointId(), error.javaClass.simpleName)
            }
    }

    fun lookup(owner: String, kind: String, resource: BatchResource, deadline: Long, cancel: Boolean = false): Mono<BatchMetadata> {
        val path = if (kind == "file") "/files/${resource.upstreamId()}" else
            "/batches/${resource.upstreamId()}" + if (cancel) "/cancel" else ""
        val method = if (cancel) HttpMethod.POST else HttpMethod.GET
        return transport.metadata(resource.endpointId(), method, path, resource.publicModel(), deadline).flatMap { reply ->
            if (nativeId(reply.json, "id") != resource.upstreamId()) throw invalidMetadata()
            if (kind == "file") Mono.just(publicFile(resource, reply)) else publicJob(owner, resource, reply)
        }
    }

    fun delete(owner: String, file: BatchResource, deadline: Long): Mono<BatchMetadata> =
        index.allowDelete(owner, file).then(Mono.defer {
            transport.metadata(file.endpointId(), HttpMethod.DELETE, "/files/${file.upstreamId()}", file.publicModel(), deadline)
        }).flatMap { reply ->
            val emptyDelete = reply.status.value() == 204 && reply.json.isEmpty
            if (!emptyDelete && (nativeId(reply.json, "id") != file.upstreamId() || !reply.json.path("deleted").isBoolean))
                throw invalidMetadata()
            if (emptyDelete) reply.json.put("deleted", true).put("object", "file.deleted")
            reply.json.put("id", file.id())
            if (!reply.json.path("deleted").booleanValue()) Mono.just(reply)
            else index.remove(owner, "file", file.id()).thenReturn(if (emptyDelete) BatchMetadata(reply.json, HttpStatus.OK) else reply)
        }

    private fun publicFile(file: BatchResource, reply: BatchMetadata): BatchMetadata {
        reply.json.put("id", file.id()).put("purpose", file.purpose())
        return reply
    }

    private fun publicJob(owner: String, job: BatchResource, reply: BatchMetadata): Mono<BatchMetadata> {
        val json = reply.json
        val input = BatchResource.publicId(owner, "file", job.endpointId(), nativeId(json, "input_file_id"))
        if (input != job.inputFileId()) throw invalidMetadata()
        json.put("id", job.id()).put("input_file_id", job.inputFileId())
        val status = json.path("status").asString("")
        val observed = if (status in setOf("completed","failed","cancelled","expired")) index.observe(owner, job, status) else Mono.empty()
        return Flux.just("output_file_id", "error_file_id").concatMap { key ->
            if (json.path(key).isMissingNode || json.path(key).isNull) return@concatMap Mono.empty<Void>()
            index.save(owner, "file", job.endpointId(), job.publicModel(), nativeId(json, key), "batch_output", job.inputFileId())
                .doOnNext { json.put(key, it.id()) }.then()
        }.then(observed).thenReturn(reply)
    }

    private fun nativeId(json: ObjectNode, field: String): String =
        json.get(field)?.takeIf { it.isString }?.stringValue()?.takeIf(::validBatchPathId) ?: throw invalidMetadata()

    private fun invalidMetadata() = ResponseStatusException(HttpStatus.BAD_GATEWAY, "Invalid upstream batch resource identifier or metadata")
}
