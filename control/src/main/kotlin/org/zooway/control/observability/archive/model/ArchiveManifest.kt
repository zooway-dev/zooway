package org.zooway.control.observability.archive.model

import org.zooway.control.observability.ObservationCursor
import org.zooway.control.observability.epochMicros
import org.zooway.control.observability.invalidReport
import org.zooway.control.observability.textValue
import org.zooway.control.observability.unavailable
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import java.util.UUID
import tools.jackson.databind.node.ObjectNode

internal val archiveKinds = setOf("media_request", "media_response", "batch_upload", "batch_request", "batch_response",
    "batch_download", "realtime_input", "realtime_output")

internal fun ObjectNode.archiveSequence(name: String): Long = get(name)?.takeIf { it.isIntegralNumber && it.canConvertToLong() }
    ?.longValue()?.takeIf { it >= 0L } ?: invalidReport("Invalid archive $name")

internal fun ObjectNode.archiveHeader(): ArchiveHeader {
    fun text(name: String) = textValue(name)?.takeIf { it.isNotBlank() && it.length <= 256 } ?: invalidReport("Missing archive $name")
    fun uuid(name: String) = try { UUID.fromString(text(name)) } catch (_: IllegalArgumentException) { invalidReport("Invalid archive $name") }
    val kind = text("kind")
    val allowed = when (textValue("service")) {
        "gateway" -> kind in archiveKinds
        "protocol" -> textValue("api") == org.zooway.common.delegation.REALTIME_API &&
            (kind == "realtime_error_input" || kind == "realtime_error_output")
        else -> false
    }
    if (!allowed) invalidReport("Invalid archive kind or source")
    val at = try { Instant.parse(textValue("capturedAt") ?: text("timestamp")).truncatedTo(ChronoUnit.MICROS) }
        catch (_: DateTimeParseException) { invalidReport("Invalid archive time") }
    val frame = get("frame")?.takeUnless { it.isNull }?.let { archiveSequence("frame") }
    if (kind.startsWith("realtime_") != (frame != null)) invalidReport("Invalid archive frame order")
    return ArchiveHeader(uuid("archiveId"),text("requestId"),text("attemptId"),uuid("teamId"),uuid("userId"),uuid("keyId"),
        text("api"),kind,textValue("contentType").orEmpty(),textValue("filename").orEmpty(),frame,at)
}

internal data class ArchiveScope(val team: UUID, val user: UUID)

internal data class ArchiveHeader(val id: UUID, val request: String, val attempt: String, val team: UUID, val user: UUID, val key: UUID,
    val api: String, val kind: String, val mime: String, val filename: String, val frame: Long?, val at: Instant) {
    fun position() = ObservationCursor(at.epochMicros(), frame ?: 0, id.toString(), "archive")
}

internal data class ArchiveManifest(val header: ArchiveHeader, val accepted: Instant) {
    fun item(bytes: Long, pieces: Long, complete: Boolean, retention: Duration): ArchiveItem = with(header) {
        ArchiveItem(id,position().token(),request,attempt,team,user,key,api,kind,mime.ifEmpty { null },filename.ifEmpty { null },
            frame ?: -1,at,accepted,accepted.plus(retention),bytes,pieces,complete)
    }
}

internal data class ArchiveItem(val id: UUID, val cursor: String, val requestId: String, val attemptId: String, val teamId: UUID,
    val userId: UUID, val keyId: UUID, val api: String, val kind: String, val contentType: String?, val filename: String?,
    val frame: Long, val timestamp: Instant, val archivedAt: Instant, val expiresAt: Instant,
    val bytes: Long, val pieces: Long, val complete: Boolean) {
    fun header() = ArchiveHeader(id,requestId,attemptId,teamId,userId,keyId,api,kind,
        contentType.orEmpty(),filename.orEmpty(),frame.takeIf { it >= 0 },timestamp)
}

internal data class ArchivePart(val id: UUID, val position: Long, val size: Long, val digest: ByteArray, val complete: Boolean,
                               val bytes: ByteArray, val externalId: String = "")

/** Sources are ordered by (archive ID, piece). A replay can straddle an operating-mode change. */
internal fun mergeArchiveParts(pg: Sequence<ArchivePart>, es: Sequence<ArchivePart>): Sequence<ArchivePart> = sequence {
    val local = pg.iterator()
    val remote = es.iterator()
    fun Iterator<ArchivePart>.nextOrNull() = if (hasNext()) next() else null
    var a = local.nextOrNull()
    var b = remote.nextOrNull()
    while (a != null || b != null) {
        val cmp = if (a == null) 1 else if (b == null) -1 else {
            val id = a.id.toString().compareTo(b.id.toString())
            if (id == 0) a.position.compareTo(b.position) else id
        }
        if (a != null && b != null && cmp == 0 &&
            (a.size != b.size || a.complete != b.complete || !a.digest.contentEquals(b.digest))) throw unavailable()
        yield(if (cmp <= 0) checkNotNull(a) else checkNotNull(b))
        if (cmp <= 0) a = local.nextOrNull()
        if (cmp >= 0) b = remote.nextOrNull()
    }
}

internal fun archiveHeader(r: ResultSet) = ArchiveHeader(r.getObject("id", UUID::class.java),r.getString("request_id"),r.getString("attempt_id"),
    r.getObject("team_id", UUID::class.java),r.getObject("user_id",UUID::class.java),r.getObject("key_id",UUID::class.java),
    r.getString("api"),r.getString("kind"),r.getString("content_type"),r.getString("filename"),r.getLong("frame").takeIf { it >= 0 },
    r.getTimestamp("occurred_at").toInstant())
