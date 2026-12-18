package org.zooway.control.tasks.metering

import org.zooway.control.events.string
import org.zooway.control.http.badInput
import org.zooway.control.http.missing
import org.zooway.control.tasks.TaskReceiptRepo
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode

internal class MediaMeterManager(
    private val receipts: TaskReceiptRepo,
    private val tx: TransactionTemplate,
    private val accept: (JsonNode) -> Boolean,
) {
    fun complete(id: String, event: JsonNode, taskId: String, terminal: Boolean) {
        tx.executeWithoutResult {
            // A receipt from a poll already in flight keeps the original binding even if the task has since been archived.
            val endpoint = event.string("endpointId") ?: badInput("Missing media endpoint")
            val bound = receipts.matches(id, event.string("teamId"), taskId, endpoint,
                event.string("publicModel"), event.string("api"))
            if (bound != true) missing()
            if (!terminal) receipts.applyMediaReceipt(event, endpoint, taskId)
            else if (!accept(event)) badInput("Invalid media usage evidence")
        }
    }
}
