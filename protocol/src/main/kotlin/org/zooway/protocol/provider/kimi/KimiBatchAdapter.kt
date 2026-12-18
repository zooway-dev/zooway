package org.zooway.protocol.provider.kimi

import org.zooway.common.tasks.validBatchPathId
import org.zooway.protocol.batch.BatchProviderAdapter
import org.zooway.protocol.batch.StandardBatchAdapter
import org.zooway.protocol.lifecycle.TaskCreationWindow
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono
import tools.jackson.databind.node.ObjectNode

// Compatible sites use the same row rules, without the private marker and create recovery.
private object CompatibleBatch : BatchProviderAdapter by StandardBatchAdapter {
    private val samplingOptions = listOf("temperature", "top_p", "n", "presence_penalty", "frequency_penalty")

    override fun rowError(request: ObjectNode): String? =
        if (samplingOptions.any(request::has)) "sampling parameters cannot be supplied for Kimi Batch" else null

    override fun prepareOutputCheck(checked: ObjectNode) {
        // The Chat profile has validated the effort. Thinking shares max_tokens on this wire.
        checked.remove("reasoning_effort")
    }
}

@Component
internal class KimiBatchAdapter : BatchProviderAdapter by CompatibleBatch {
    override val usageFormat = "kimi-chat"
    override val supportsCreateRecovery = true
    private val marker = "_gateway_submission"

    override fun forProvider(providerId: String) = if (providerId == "kimi-official") this else CompatibleBatch

    override fun mark(request: ObjectNode, attemptId: String) {
        val metadata = request.get("metadata") as? ObjectNode ?: request.putObject("metadata")
        if (metadata.has(marker)) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Reserved Batch metadata key: $marker")
        // Kimi allows 16 client fields. Preserve a full, valid metadata object.
        if (metadata.size() < 16) metadata.put(marker, attemptId)
    }

    override fun publicMetadata(reply: ObjectNode) { (reply.get("metadata") as? ObjectNode)?.remove(marker) }

    /** Only a positive, unique match can recover ownership. Absence in the list never authorizes another POST. */
    override fun find(file: String, attempt: String, window: TaskCreationWindow, fetch: (String?) -> Mono<ObjectNode>): Mono<String> {
        val cursors = mutableSetOf<String>()
        var found: String? = null
        fun page(after: String?): Mono<String> = fetch(after).flatMap { reply ->
            val rows = reply.path("data")
            if (!rows.isArray || !reply.path("has_more").isBoolean) throw ResponseStatusException(HttpStatus.BAD_GATEWAY)
            for (row in rows) {
                if (row.path("input_file_id").asString("") != file || row.path("metadata").path(marker).asString("") != attempt) continue
                val created = row.path("created_at")
                if (!created.isIntegralNumber || !created.canConvertToLong())
                    throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "Missing creation time on a matching Batch receipt")
                if (!window.includesSeconds(created.longValue())) continue
                val id = row.path("id").asString("")
                if (!validBatchPathId(id) || (found != null && found != id)) throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "Ambiguous Batch receipt")
                found = id
            }
            if (!reply.path("has_more").asBoolean()) return@flatMap Mono.justOrEmpty(found)
            val cursor = rows.lastOrNull()?.path("id")?.asString("")
            if (cursor == null || !validBatchPathId(cursor) || !cursors.add(cursor) || cursors.size >= 50) return@flatMap Mono.empty()
            page(cursor)
        }
        return page(null)
    }
}
