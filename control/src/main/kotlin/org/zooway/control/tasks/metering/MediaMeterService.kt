package org.zooway.control.tasks.metering

import org.zooway.common.billing.MediaMeterJob
import org.zooway.common.media.MediaSubmission
import org.zooway.control.events.string
import org.zooway.control.http.badInput
import org.zooway.control.tasks.TaskReceiptRepo
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

@Service
internal class MediaMeterService(
    private val receipts: TaskReceiptRepo,
    private val manager: MediaMeterManager,
    private val mapper: ObjectMapper,
) {
    fun claim(endpoints: Set<String>): List<MediaMeterJob> {
        if (endpoints.isEmpty()) return emptyList()
        return receipts.claimPoll(endpoints) { r, _ ->
            MediaMeterJob(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5),
                r.getString(6)?.let { mapper.readValue(it, MediaSubmission::class.java) })
        }
    }

    fun complete(id: String, event: JsonNode) {
        val taskId = event.string("nativeTaskId")?.takeIf(String::isNotBlank) ?: badInput("Missing provider task ID")
        val terminal = event.string("taskStatus") in setOf("SUCCEEDED", "FAILED", "CANCELED", "UNKNOWN")
        if (event.string("event") != "media_upstream_result" || event.string("operation") != "query"
            || (!terminal && event.string("taskStatus") !in setOf("PENDING","RUNNING"))) badInput("Expected media task evidence")
        manager.complete(id, event, taskId, terminal)
    }
}
