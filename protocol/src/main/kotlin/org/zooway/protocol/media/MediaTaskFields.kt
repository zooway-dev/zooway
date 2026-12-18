package org.zooway.protocol.media

import org.zooway.common.media.finalMediaStatuses
import org.zooway.common.media.validMediaId
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.lifecycle.TaskCreationWindow
import java.net.URI
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.util.UriComponentsBuilder
import reactor.core.publisher.Mono
import tools.jackson.databind.node.ObjectNode

internal interface MediaTaskFields {
    fun id(result: ObjectNode): String?
    fun replaceId(result: ObjectNode, id: String)
    fun status(result: ObjectNode?, missing: Boolean): String?
    fun validatePoll(result: ObjectNode) {}
    val failedTask: (ObjectNode) -> Boolean get() = { false }
    fun pollError(receipt: ObjectNode?): String? = null
}

// A synchronous image API can also carry an output.task_id. Keep it in the evidence.
internal object OutputTaskFields : MediaTaskFields {
    private val states = finalMediaStatuses + setOf("PENDING", "RUNNING", "UNKNOWN")
    override fun id(result: ObjectNode): String? = result.path("output").get("task_id")?.takeIf { it.isString }?.stringValue()
    override fun replaceId(result: ObjectNode, id: String) { (result.get("output") as ObjectNode).put("task_id", id) }
    override fun status(result: ObjectNode?, missing: Boolean): String? =
        result?.path("output")?.get("task_status")?.takeIf { it.isString }?.stringValue()?.takeIf(states::contains)
}

internal fun MediaTaskFields.taskId(result: ObjectNode): String? = id(result)?.takeIf(::validMediaId)

internal fun MediaTaskFields.verifiedTaskId(result: ObjectNode, expected: String?): String {
    val id = taskId(result)
    if (id == null || (expected != null && id != expected))
        throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "Invalid media task identifier from provider")
    if (expected != null) validatePoll(result)
    return id
}

internal interface MediaTaskList {
    val path: String
    val createHeader: Pair<String, String>? get() = null
    val canDelete: Boolean get() = false
    val tracesRequestIds: Boolean get() = false
    fun supports(endpoint: UpstreamEndpoint): Boolean
    fun page(base: UriComponentsBuilder, model: String, window: TaskCreationWindow, page: Int,
             expectedRequestId: String?, fetch: (URI) -> Mono<ObjectNode>): Mono<MediaTaskPage>
}

internal data class ListedTask(val id: String, val createRequestId: String?)
internal data class MediaTaskPage(val candidates: List<ListedTask>, val more: Boolean) {
    companion object { const val SIZE = 20 }
}
