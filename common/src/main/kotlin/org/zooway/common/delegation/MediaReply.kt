package org.zooway.common.delegation

import org.zooway.common.media.AcceptedMediaTask
import org.zooway.common.media.MediaApi
import org.zooway.common.media.finalMediaStatuses
import org.zooway.common.media.validMediaId
import org.zooway.common.tasks.ProviderTaskTrace
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.util.UriUtils
import reactor.core.publisher.Mono
import tools.jackson.core.JacksonException
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

const val MEDIA_SUBMISSION = "X-Gateway-Media-Submission"
const val MEDIA_ACCEPTANCE = "X-Gateway-Media-Acceptance"
const val MEDIA_CREATE_TRACE = "X-Gateway-Media-Create-Trace"
const val MEDIA_TERMINAL_STATUS = "X-Gateway-Media-Terminal-Status"

class MediaReply(status: HttpStatusCode, type: MediaType?, json: ObjectNode?, bytes: ByteArray?, retryAfter: String? = null) :
    HttpReply(status, type, json, bytes, retryAfter) {
    var evidence: ObjectNode? = null
    var terminalTaskStatus: String? = null
        get() = evidence?.get("taskStatus")?.takeIf { it.isString }?.stringValue()?.takeIf { it in finalMediaStatuses } ?: field
    var acceptedTask: AcceptedMediaTask? = null
    var createTrace: ProviderTaskTrace? = null

    // A missing video or an expired task can still have accounting evidence for its owner.
    fun evidenceOnly(): MediaReply = if (json == null && evidence?.path("taskStatus")?.asString("") !in setOf("SUCCEEDED", "UNKNOWN")) this else {
        val receipt = evidence ?: throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "Missing media receipt")
        MediaReply(HttpStatus.OK, MediaType.APPLICATION_JSON, receipt, null)
    }

}

fun mediaFailure(to: ServerHttpResponse, mapper: ObjectMapper, api: MediaApi?, error: Throwable): Mono<Void> {
    if (to.isCommitted) return Mono.error(error)
    to.headers.remove(ProviderTaskError.HEADER)
    return mediaErrorReply(mapper, api, error).write(to, mapper)
}

fun mediaErrorReply(mapper: ObjectMapper, api: MediaApi?, error: Throwable): MediaReply {
    val (status, bytes) = localError(mapper, error,
        nested = api in setOf(MediaApi.OPENAI_IMAGE, MediaApi.ARK_IMAGE, MediaApi.ARK_VIDEO), openAi = api == MediaApi.OPENAI_IMAGE)
    return MediaReply(status, MediaType.APPLICATION_JSON, null, bytes)
}

class MediaJson(mapper: ObjectMapper, maxBytes: Int) : HttpResponseReader<MediaReply>(mapper, maxBytes, ::MediaReply) {
    fun delegationReply(response: ClientResponse): Mono<MediaReply> = delegated(response).doOnNext { reply ->
        val headers = response.headers().asHttpHeaders()
        if (reply.status.is2xxSuccessful) reply.acceptedTask = acceptance(response)
        else headers.getFirst(MEDIA_CREATE_TRACE)?.let { header ->
            reply.createTrace = mapper.readValue(UriUtils.decode(header, Charsets.UTF_8), ProviderTaskTrace::class.java)
        }
        reply.terminalTaskStatus = headers[MEDIA_TERMINAL_STATUS]?.singleOrNull()?.takeIf { it in finalMediaStatuses }
    }

    private fun acceptance(response: ClientResponse): AcceptedMediaTask? {
        val value = response.headers().asHttpHeaders().getFirst(MEDIA_ACCEPTANCE) ?: return null
        val receipt = try { mapper.readValue(value, AcceptedMediaTask::class.java) } catch (_: JacksonException) { null }
        if (receipt?.nativeId() == null || !validMediaId(receipt.nativeId()) || receipt.startedAt() == null)
            throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "Invalid media acceptance from Protocol")
        return receipt
    }
}
