package org.zooway.protocol.batch

import org.zooway.common.tasks.validBatchPathId
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

const val BATCH_PROVIDER_HEADER = "X-Gateway-Batch-Provider"
internal enum class BatchOperation { UPLOAD, CREATE, CONTENT, USAGE, ITEM, FIND_ACCEPTED }

internal fun batchOperation(method: HttpMethod, path: String): BatchOperation {
    val parts = path.split('/')
    if (parts.first() == "" && parts.size == 2 && method == HttpMethod.POST) {
        if (parts[1] == "files") return BatchOperation.UPLOAD
        if (parts[1] == "batches") return BatchOperation.CREATE
    }
    if (parts.first() != "" || parts.size !in 3..4 || !validBatchPathId(parts[2])) throw ResponseStatusException(HttpStatus.BAD_REQUEST)
    if (parts.size == 4 && parts[1] == "accepted" && method == HttpMethod.GET && parts[3].toLongOrNull() != null) return BatchOperation.FIND_ACCEPTED
    if (parts[1] == "files" && parts.size == 3 && method in setOf(HttpMethod.GET, HttpMethod.DELETE)) return BatchOperation.ITEM
    if (parts[1] == "files" && parts.size == 4 && parts[3] == "content" && method == HttpMethod.GET) return BatchOperation.CONTENT
    if (parts[1] == "files" && parts.size == 4 && parts[3] == "usage" && method == HttpMethod.GET) return BatchOperation.USAGE
    if (parts[1] == "batches" && parts.size == 3 && method == HttpMethod.GET) return BatchOperation.ITEM
    if (parts[1] == "batches" && parts.size == 4 && parts[3] == "cancel" && method == HttpMethod.POST) return BatchOperation.ITEM
    throw ResponseStatusException(HttpStatus.BAD_REQUEST)
}
