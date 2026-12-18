package org.zooway.control.observability.inference.model

import org.zooway.control.observability.ObservationCursor
import java.time.Instant
import java.time.temporal.ChronoUnit

internal val inferenceEvents = setOf("chat_requesting","gateway_error_response","send_to_provider","send_to_provider_delta",
    "received_no_stream_info","protocol_error_response","sse_answer","sse_chunk")
internal data class PortalDelivery(val attemptId: String, val publicModel: String?, val api: String = "")
internal data class FrameKey(val attempt: String, val kind: String, val index: Long)
internal fun ObservationCursor.frame() = FrameKey(identity, kind, index)
internal data class FramePart(val frame: FrameKey, val piece: Long, val size: Long, val complete: Boolean,
                             val body: ByteArray, val output: ByteArray, val elasticId: String)

// A PG block's partition key is its final numbered frame. Every frame in it belongs to this same UTC minute.
internal fun inferenceStorageMinute(at: Instant): Instant = at.truncatedTo(ChronoUnit.MINUTES)
internal fun inferenceStorageUntil(to: Instant): Instant = inferenceStorageMinute(to.minusNanos(1)).plusSeconds(60)
