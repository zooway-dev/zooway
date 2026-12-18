package org.zooway.protocol.lifecycle

import java.time.Instant
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

/** Provider clocks may differ by a minute. A create has the existing 300-second Protocol deadline. */
internal class TaskCreationWindow(dispatchedAt: Long) {
    private val now = System.currentTimeMillis()
    init {
        if (dispatchedAt <= 0 || dispatchedAt > now + 60_000) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid task dispatch time")
    }
    val from: Instant = Instant.ofEpochMilli(dispatchedAt - 60_000)
    val until: Instant = Instant.ofEpochMilli(minOf(dispatchedAt + 300_000, now) + 60_000)
    fun includesMillis(value: Long) = value in from.toEpochMilli()..until.toEpochMilli()
    fun includesSeconds(value: Long) = value in from.epochSecond..until.epochSecond
}
