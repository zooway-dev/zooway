package org.zooway.gateway.media

import org.zooway.common.delegation.MediaReply
import org.zooway.common.delegation.mediaFailure
import org.zooway.common.media.MediaApi
import org.zooway.common.media.MediaTaskCollection
import org.zooway.common.media.finalMediaStatuses
import org.zooway.common.tasks.BatchResource
import org.zooway.gateway.access.ManagedAccess
import org.zooway.gateway.api.paths.MediaEndpoints
import org.zooway.gateway.api.paths.taskPath
import org.zooway.gateway.config.GatewaySettings
import org.zooway.gateway.tasks.TaskResourceIndex
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

@Component
internal class MediaTasks(private val accounts: ManagedAccess, private val index: TaskResourceIndex, private val transport: MediaTransport,
                                  private val collector: MediaUsageCollector, private val mapper: ObjectMapper,
                                  gateway: GatewaySettings) {
    private val timeout = gateway.requestTimeout

    fun get(id: String, exchange: ServerWebExchange): Mono<Void> {
        val collection = exchange.request.path.pathWithinApplication().value().substringBeforeLast('/')
        return handle(exchange, collection) { owner, deadline ->
            owned(owner, id, collection).flatMap { task -> fetch(owner, task, deadline) }
        }
    }

    fun listByCursor(exchange: ServerWebExchange) = handle(exchange, exchange.request.path.pathWithinApplication().value()) { owner, _ ->
        val params = exchange.request.queryParams
        if (params.keys.any { it !in setOf("after", "page_size") }) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Use after and page_size to list owned tasks")
        }
        val size = (params.getFirst("page_size") ?: "10").toIntOrNull()?.takeIf { it in 1..100 }
            ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "page_size must be between 1 and 100")
        index.list(owner, "media", params.getFirst("after"), size + 1, false, "media_task", MediaTaskCollection.CURSOR.apis).map { records ->
            val page = records.take(size)
            val result = mapper.createObjectNode().put("has_more", records.size > size)
                .put("next_cursor", page.lastOrNull()?.id()?.takeIf { records.size > size })
            val rows = result.putArray("data")
            for (task in page) rows.addObject().put("task_id", task.id()).put("model_name", task.publicModel()).put("gmt_create", task.createdAt())
            MediaReply(HttpStatus.OK, MediaType.APPLICATION_JSON, result, null)
        }
    }

    fun listByPage(exchange: ServerWebExchange) = handle(exchange, exchange.request.path.pathWithinApplication().value()) { owner, deadline ->
        val params = exchange.request.queryParams
        if (params.keys.any { it !in setOf("page_num", "page_size") }) throw ResponseStatusException(HttpStatus.BAD_REQUEST,
            "This team task list supports page_num and page_size")
        fun number(name: String, default: Int): Int {
            val values = params[name] ?: return default
            return values.singleOrNull()?.toIntOrNull()?.takeIf { it in 1..500 }
                ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected $name between 1 and 500")
        }
        index.mediaPage(owner, MediaTaskCollection.NUMBERED.apis, number("page_num", 1), number("page_size", 20)).flatMap { page ->
            Flux.fromIterable(page.items()).flatMapSequential({ task -> listItem(owner, task, deadline) }, 2).collectList().map { items ->
                val result = mapper.createObjectNode().put("total", page.total())
                result.putArray("items").addAll(items)
                MediaReply(HttpStatus.OK, MediaType.APPLICATION_JSON, result, null)
            }
        }
    }

    private fun listItem(owner: String, task: BatchResource, deadline: Long): Mono<ObjectNode> = fetch(owner, task, deadline).map { reply ->
        when {
            reply.status.is2xxSuccessful && reply.json != null -> checkNotNull(reply.json)
            reply.status == HttpStatus.NOT_FOUND -> mapper.createObjectNode().put("id", task.id())
                .put("model", task.publicModel()).put("unavailable", true)
            else -> throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "Cannot read an owned video task")
        }
    }

    fun delete(id: String, exchange: ServerWebExchange): Mono<Void> {
        val collection = exchange.request.path.pathWithinApplication().value().substringBeforeLast('/')
        return handle(exchange, collection) { owner, deadline ->
            owned(owner, id, collection).flatMap { task -> deleteOwned(owner, task, deadline) }
        }
    }

    // A deletion can remove the last copy of a terminal receipt. Acknowledge it in Control before releasing the binding.
    private fun deleteOwned(owner: String, task: BatchResource, deadline: Long): Mono<MediaReply> =
        fetch(owner, task, deadline, evidence = true).flatMap { before ->
            val receipt = before.json ?: return@flatMap Mono.just(before)
            val status = verifiedStatus(task, receipt)
            val terminal = status in finalMediaStatuses || status == "UNKNOWN"
            val captured = if (terminal) persist(task, receipt) else Mono.empty()
            captured.then(Mono.defer { fetch(owner, task, deadline, delete = true) }).flatMap { deleted ->
                when {
                    terminal && (deleted.status.is2xxSuccessful || deleted.status == HttpStatus.NOT_FOUND) ->
                        index.remove(owner, "media", task.id()).thenReturn(deleted)
                    deleted.status.is2xxSuccessful -> afterCancel(owner, task, deadline).thenReturn(deleted)
                    else -> Mono.just(deleted)
                }
            }
        }.cache()

    private fun afterCancel(owner: String, task: BatchResource, deadline: Long): Mono<Void> =
        fetch(owner, task, deadline, evidence = true).flatMap { reply ->
            val receipt = reply.json ?: return@flatMap Mono.empty()
            when (verifiedStatus(task, receipt)) {
                "UNKNOWN" -> persist(task, receipt).then(index.remove(owner, "media", task.id()))
                in finalMediaStatuses -> persist(task, receipt) // A cancelled task remains queryable.
                else -> Mono.empty()
            }
        }

    private fun verifiedStatus(task: BatchResource, receipt: ObjectNode): String? {
        if (receipt.path("nativeTaskId").asString("") != task.upstreamId()) throw ResponseStatusException(HttpStatus.BAD_GATEWAY,
            "Unexpected video task receipt")
        return receipt.get("taskStatus")?.asString("")
    }

    private fun persist(task: BatchResource, receipt: ObjectNode): Mono<Void> =
        collector.complete(task.id(), receipt)

    private fun owned(owner: String, id: String, collection: String): Mono<BatchResource> = index.get(owner, "media", id)
        .filter { MediaApi.taskApi(it.mediaSubmission()?.api()).taskPath == collection }
        .switchIfEmpty(Mono.error { ResponseStatusException(HttpStatus.NOT_FOUND) })

    private fun fetch(owner: String, task: BatchResource, deadline: Long, evidence: Boolean = false, delete: Boolean = false) =
        transport.call(task.endpointId(), MediaApi.taskApi(task.mediaSubmission()?.api()), task.publicModel(), owner, deadline, null, task.upstreamId(),
            evidenceOnly = evidence, submission = task.mediaSubmission(), delete = delete).flatMap { reply ->
            val terminal = reply.terminalTaskStatus
            if (terminal != null && !evidence && !delete) index.observe(owner, task, terminal).thenReturn(reply) else Mono.just(reply)
        }

    private fun handle(exchange: ServerWebExchange, collection: String, work: (String, Long) -> Mono<MediaReply>): Mono<Void> = Mono.defer {
        val deadline = System.currentTimeMillis() + timeout.toMillis()
        exchange.response.headers.cacheControl = "no-store"
        accounts.owner().flatMap { owner -> work(owner, deadline) }
            .flatMap { it.write(exchange.response, mapper) }.timeout(timeout)
    }.onErrorResume(Exception::class.java) { mediaFailure(exchange.response, mapper, MediaEndpoints.create[collection], it) }
}
