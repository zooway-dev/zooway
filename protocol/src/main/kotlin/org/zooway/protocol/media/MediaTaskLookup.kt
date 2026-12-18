package org.zooway.protocol.media

import org.zooway.common.media.AcceptedMediaTask
import org.zooway.common.tasks.TaskSubmission
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.lifecycle.TaskCreationWindow
import java.net.URI
import org.slf4j.LoggerFactory
import org.springframework.web.util.UriComponentsBuilder
import reactor.core.publisher.Mono
import tools.jackson.databind.node.ObjectNode

private val lookupLog = LoggerFactory.getLogger("org.zooway.protocol.media.MediaTaskLookup")

internal fun findListedMediaTask(task: TaskSubmission, handler: MediaApiHandler, endpoint: UpstreamEndpoint,
                                 fetch: (URI) -> Mono<ObjectNode>): Mono<AcceptedMediaTask> {
    val tasks = handler.tasks ?: return Mono.empty()
    if (!tasks.supports(endpoint)) return Mono.empty()
    val trace = task.providerTrace()
    if (trace != null && (trace.providerId() != endpoint.providerId || !trace.usable())) return Mono.empty()
    val model = trace?.outboundModel() ?: endpoint.outboundModel
    val window = TaskCreationWindow(trace?.startedAt()?.toEpochMilli() ?: requireNotNull(task.dispatchedAt()))
    val candidates = linkedSetOf<String>()
    val exact = mutableSetOf<String>()
    fun scan(number: Int): Mono<AcceptedMediaTask> {
        val base = UriComponentsBuilder.fromUri(endpoint.baseUrl).path(tasks.path)
        return tasks.page(base, model, window, number, trace?.providerRequestId(), fetch).flatMap { page ->
            for (row in page.candidates) {
                candidates.add(row.id)
                if (tasks.tracesRequestIds && trace != null && row.createRequestId == trace.providerRequestId()) exact.add(row.id)
            }
            if (page.more && number < 50) return@flatMap scan(number + 1)
            lookupLog.info("Provider task list endpoint={} pages={} complete={} candidates={} sampleIds={} exactMatches={}",
                endpoint.id, number, !page.more, candidates.size, candidates.take(5), exact.size)
            val id = exact.singleOrNull()
            if (page.more || id == null || trace == null) Mono.empty()
            else Mono.just(AcceptedMediaTask(id, trace.startedAt(), null, null))
        }
    }
    return scan(1)
}
