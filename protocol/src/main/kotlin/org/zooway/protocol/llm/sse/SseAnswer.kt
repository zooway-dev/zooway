package org.zooway.protocol.llm.sse

import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

/** One upstream subscription writes complete semantic parts. Long answers have ordered continuation records. */
internal class SseAnswer(
    private val protocol: String,
    private val mapper: ObjectMapper,
    private val project: (AnswerParts, String?, ObjectNode) -> Unit,
    private val write: (Long, ByteArray) -> Unit,
) {
    private val parts = AnswerParts(mapper, protocol == "openai-responses", ::checkpoint)
    private var index = 0L
    @Volatile private var active = false
    @Volatile private var partial = -1L
    private var partialBytes = 0L
    private var invalid = 0L
    private var badIndex = -1L
    private var issue = ""
    private var stopped = false

    fun start() { active = true }

    fun piece(event: Long, bytes: Int, complete: Boolean) {
        if (complete && partial < 0L) return
        synchronized(this) {
            if (stopped) return
            if (complete && partial == event) { partial = -1; partialBytes = 0 }
            if (!complete) {
                if (partial != event) partialBytes = 0
                partial = event
                partialBytes += bytes
            }
        }
    }

    @Synchronized fun issue(event: Long, reason: String) {
        if (stopped || badIndex == event) return
        badIndex = event
        invalid++
        issue = reason
    }

    // Netty delivers events serially. A deadline/forced stop can finish on another thread during an event.
    // The monitor is per attempt and covers only the projection and enqueue to the nonblocking diagnostic appender.
    @Synchronized fun accept(kind: String?, body: ObjectNode) {
        if (stopped) return
        project(parts, kind, body)
    }

    @Synchronized fun finish(reason: String, usage: ObjectNode?, ttftMs: Long?, completed: Boolean, detached: Boolean) {
        if (!active || stopped) return
        stopped = true
        val row = record(true).put("reason", reason).put("downstreamDetached", detached)
        row.put("interrupted", !(completed || (protocol == "google-gemini" && reason == "eof" && parts.sawFinish)))
        if (invalid > 0 || partial >= 0) {
            row.put("projectionIncomplete", true).put("invalidEvents", invalid)
            if (invalid > 0) row.put("lastInvalidEvent", badIndex).put("lastIssue", issue)
            if (partial >= 0) row.put("unfinishedEvent", partial).put("unfinishedBytes", partialBytes)
        }
        row.set("usage", usage)
        row.put("ttftMs", ttftMs)
        write(index, mapper.writeValueAsBytes(row))
    }

    private fun checkpoint() {
        write(index, mapper.writeValueAsBytes(record(false)))
        index++
    }

    private fun record(final: Boolean): ObjectNode {
        val row = mapper.createObjectNode().put("protocol", protocol).put("partIndex", index).put("final", final)
        parts.drainInto(row)
        return row
    }
}
