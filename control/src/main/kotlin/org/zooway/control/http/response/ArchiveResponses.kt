package org.zooway.control.http.response

import org.zooway.control.observability.archive.RequestArchiveService
import org.zooway.control.observability.archive.model.ArchiveScope
import org.zooway.control.observability.archive.model.archiveKinds
import org.zooway.control.http.ControlProblem
import org.zooway.control.http.HistoryWindow
import org.zooway.control.config.INFERENCE_CAPTURE_DISABLED
import org.zooway.control.config.CAPTURE_DISABLED_DETAIL
import java.util.UUID
import java.time.Instant
import org.springframework.http.CacheControl
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody

internal fun RequestArchiveService.archivePage(scope: ArchiveScope?, request: String?, key: UUID?, after: String, limit: Int,
                                        from: Instant?, to: Instant?, teamId: UUID? = null): ResponseEntity<*> {
    if (limit !in 1..100) throw ResponseStatusException(HttpStatus.BAD_REQUEST)
    val window = if (request.isNullOrBlank() || from != null || to != null)
        HistoryWindow.require(from,to,HistoryWindow.OBSERVATION_DAYS) else null
    if (!captureEnabled) return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(mapOf(
        "capture" to "none", "code" to INFERENCE_CAPTURE_DISABLED, "detail" to CAPTURE_DISABLED_DETAIL,
        "captureKinds" to emptyList<String>(), "retentionSeconds" to 0, "items" to emptyList<Any>(), "nextCursor" to null))
    val rows = list(scope, request, key, after, limit + 1, window = window, teamId = teamId)
    val items = rows.take(limit)
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(mapOf(
        "retentionSeconds" to retention.seconds, "captureKinds" to archiveKinds,
        "items" to items, "nextCursor" to items.lastOrNull()?.cursor?.takeIf { rows.size > limit }))
}

internal fun RequestArchiveService.archiveContent(scope: ArchiveScope?, request: String?, id: UUID): ResponseEntity<StreamingResponseBody> {
    if (!captureEnabled) throw ControlProblem(HttpStatus.NOT_FOUND,INFERENCE_CAPTURE_DISABLED,"archiveId",CAPTURE_DISABLED_DETAIL)
    val item = list(scope, request, null, "0", 1, id).singleOrNull() ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
    val disposition = ContentDisposition.attachment().filename(item.filename?.takeIf { it.isNotEmpty() } ?: id.toString(), Charsets.UTF_8).build()
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_OCTET_STREAM)
        .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString()).header("X-Content-Type-Options", "nosniff")
        .header("X-Archive-Complete", item.complete.toString()).contentLength(item.bytes)
        .body(StreamingResponseBody { output -> write(item, output) })
}
