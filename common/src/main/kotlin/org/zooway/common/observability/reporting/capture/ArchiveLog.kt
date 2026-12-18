package org.zooway.common.observability.reporting.capture

import org.zooway.common.id.UuidV7
import org.zooway.common.observability.AttemptRef
import org.zooway.common.observability.RuntimeEvent
import java.nio.ByteBuffer
import java.time.Instant
import java.util.UUID
import org.springframework.core.io.buffer.DataBuffer

/** One HTTP body or WebSocket frame. Its single subscriber owns the piece sequence. */
class ArchiveLog(
    private val service: String, private val ref: AttemptRef, private val team: UUID, private val user: UUID,
    private val key: UUID, private val api: String, private val kind: String, private val mime: String?,
    private val filename: String? = null, private val frame: Long? = null,
) {
    private val id = UuidV7.create()
    private val at = Instant.now()
    private var piece = 0L

    fun buffer(data: DataBuffer, final: Boolean = false) {
        var pos = data.readPosition()
        val end = data.writePosition()
        if (pos == end && final) finish()
        while (pos < end) {
            val bytes = ByteArray(minOf(end - pos, InferenceLog.PIECE_BYTES))
            data.toByteBuffer(pos, ByteBuffer.wrap(bytes), 0, bytes.size)
            pos += bytes.size
            write(bytes, final && pos == end)
        }
    }

    fun finish() = write(byteArrayOf(), true)

    private fun write(bytes: ByteArray, complete: Boolean) {
        val event = RuntimeEvent(service, "archive_piece", at, ref.requestId(), ref.attemptId())
        event["archiveId"] = id
        event["teamId"] = team
        event["userId"] = user
        event["keyId"] = key
        event["api"] = api
        event["kind"] = kind
        event["contentType"] = mime
        event["filename"] = filename
        event["frame"] = frame
        event["piece"] = piece++
        event["complete"] = complete
        event["body"] = bytes
        InferenceLog.append(event)
    }
}
