package org.zooway.gateway.media

import org.zooway.common.delegation.MediaReply
import org.zooway.common.media.MediaApi
import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.tasks.TaskSubmission
import org.zooway.gateway.tasks.SubmissionStore
import org.zooway.gateway.tasks.TaskResourceIndex
import java.time.Instant
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono
import tools.jackson.databind.node.ObjectNode

/** Live and recovered submissions persist the same create trace and acceptance evidence. */
@Component
internal class MediaTaskSender(
    private val media: MediaTransport, private val store: SubmissionStore, private val index: TaskResourceIndex
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun send(task: TaskSubmission, api: MediaApi, request: ObjectNode, deadline: Long,
             limits: MediaPrepaidLimits?): Mono<MediaReply> {
        val start = Instant.ofEpochMilli(task.createdAt())
        return media.call(task.endpointId(), api, task.publicModel(), task.owner(), deadline, request, null, gatewayStartedAt = start, prepaidLimits = limits,
            onCreateTrace = { trace ->
                store.remember(task, trace).onErrorResume { error ->
                    log.warn("Could not record media create trace endpoint={} reason={}", task.endpointId(), error.javaClass.simpleName)
                    Mono.empty()
                }
            })
            .flatMap { reply ->
                if (reply.json == null) return@flatMap Mono.just(reply)
                val accepted = reply.acceptedTask ?: throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "Missing media acceptance from Protocol")
                val evidence = accepted.submission(api.id, task.attempt(), start)
                index.save(task.owner(), "media", task.endpointId(), task.publicModel(), accepted.nativeId(), "media_task",
                    mediaSubmission = evidence).thenReturn(reply)
            }
    }
}
