package org.zooway.common.delegation

import org.zooway.common.billing.BillingMode
import org.zooway.common.billing.RealtimeFunding
import org.zooway.common.observability.AttemptRef
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.util.UriUtils

const val REALTIME_API = "dashscope-realtime"

data class RealtimeCall(
    val attempt: AttemptRef, val publicModel: String, val deadlineMs: Long,
    val teamId: UUID? = null, val userId: UUID? = null, val keyId: UUID? = null, val limits: RealtimeFunding.Limits? = null,
) {
    fun funding(endpoint: String, at: Instant) = RealtimeFunding(teamId,keyId,attempt.requestId(),attempt.attemptId(),publicModel,endpoint,at)

    fun headers() = HttpHeaders().apply {
        limits?.let { set("X-Gateway-Realtime-Limits", "${it.pendingAudioSeconds()},${it.sessionAudioSeconds()},${it.maxRounds()}") }
        set(BillingMode.HEADER, BillingMode.current.wire)
        set("X-Request-Id", attempt.requestId())
        set("X-Attempt-Id", attempt.attemptId())
        set("X-Request-Deadline-Ms", deadlineMs.toString())
        set("X-Gateway-Public-Model", UriUtils.encode(publicModel, Charsets.UTF_8))
        teamId?.let { set("X-Gateway-Team-Id", it.toString()) }
        userId?.let { set("X-Gateway-User-Id", it.toString()) }
        keyId?.let { set("X-Gateway-Key-Id", it.toString()) }
    }

    companion object {
        fun from(headers: HttpHeaders, attempt: AttemptRef): RealtimeCall {
            fun invalid(): Nothing = throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid Realtime delegation")
            fun role(name: String): UUID? {
                val values = headers[name] ?: return null
                return try { UUID.fromString(values.singleOrNull() ?: invalid()) } catch (_: IllegalArgumentException) { invalid() }
            }
            val model = try {
                UriUtils.decode(headers["X-Gateway-Public-Model"]?.singleOrNull() ?: invalid(), Charsets.UTF_8)
            } catch (_: IllegalArgumentException) { invalid() }
            if (model.isBlank() || model.any(Char::isISOControl)) invalid()
            val deadline = headers["X-Request-Deadline-Ms"]?.singleOrNull()?.toLongOrNull() ?: invalid()
            val limits = headers["X-Gateway-Realtime-Limits"]?.let { values ->
                val parts = values.singleOrNull()?.split(',') ?: invalid()
                if (parts.size != 3) invalid()
                try { RealtimeFunding.Limits(parts[0].toInt(), parts[1].toInt(), parts[2].toInt()) }
                catch (_: IllegalArgumentException) { invalid() }
            }
            return RealtimeCall(attempt, model, deadline, role("X-Gateway-Team-Id"), role("X-Gateway-User-Id"), role("X-Gateway-Key-Id"), limits)
        }
    }
}
