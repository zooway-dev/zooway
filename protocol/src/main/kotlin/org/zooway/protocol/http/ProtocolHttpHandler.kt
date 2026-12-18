package org.zooway.protocol.http

import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.InferenceApi
import org.zooway.common.delegation.INFERENCE_PATH
import org.zooway.common.delegation.REALTIME_API
import org.zooway.common.lifecycle.InFlightCalls
import org.zooway.common.lifecycle.Readiness
import org.zooway.common.media.MediaApi
import org.zooway.common.metrics.NodeMetrics
import org.zooway.common.observability.AttemptRef
import org.zooway.common.observability.RuntimeEvent
import org.zooway.common.observability.context.withAttempt
import org.zooway.protocol.events.ProtocolEvents
import java.time.Instant
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.server.reactive.HttpHandler
import org.springframework.http.server.reactive.HttpHandlerDecoratorFactory
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono
import reactor.core.publisher.SignalType

@Component
internal class ProtocolHttpHandler(private val shutdown: InFlightCalls) : HttpHandlerDecoratorFactory {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun apply(next: HttpHandler): HttpHandler = decorate(next, checkAdmission = true)

    fun decorate(next: HttpHandler, checkAdmission: Boolean): HttpHandler = HttpHandler { request, response ->
        if (request.path.pathWithinApplication().value() == Readiness.PATH) return@HttpHandler next.handle(request, response)
        val headers = request.headers
        val requestId = headers.singleId("X-Request-Id")
        val attemptId = headers.singleId("X-Attempt-Id")
        val startedAt = Instant.now()
        val startedNanos = System.nanoTime()
        val path = request.path.pathWithinApplication().value()
        val api = when {
            path.startsWith("$INFERENCE_PATH/") -> {
                val separator = path.indexOf('/', INFERENCE_PATH.length + 1)
                if (separator > INFERENCE_PATH.length + 1)
                    path.substring(separator + 1).takeIf(InferenceApi::recognizes) ?: "unmatched"
                else "unmatched"
            }
            path.startsWith("/internal/batch/") -> "openai-batch"
            path == "/internal/realtime" -> REALTIME_API
            path.startsWith("/internal/media/") -> {
                val name = path.removePrefix("/internal/media/").substringAfter('/').substringBefore('/')
                MediaApi.entries.firstOrNull { it.id == name }?.id ?: "media"
            }
            else -> ChatApi.entries.firstOrNull { path == "/internal/${it.path}" }?.path ?: "unmatched"
        }
        val handling = Mono.defer { next.handle(request, response) }
        val source = if (checkAdmission && api != "unmatched") NodeMetrics.countSse(response, handling)
            .doOnSubscribe { NodeMetrics.protocolEntered() }.doFinally { NodeMetrics.protocolLeft() } else handling
        val handled = shutdown.trackRequest(response, source, checkAdmission) { signal ->
            val status = response.statusCode
            val terminalLog = if (signal == SignalType.ON_ERROR || status?.isError == true) log.atWarn() else log.atDebug()
            terminalLog.log("Protocol response finished requestId={} attemptId={} status={} signal={}",
                requestId, attemptId, status?.value(), signal)
            ProtocolEvents.trace(RuntimeEvent("protocol", "protocol_request_finished", Instant.now(), requestId, attemptId).apply {
                put("api", api)
                put("startedAt", startedAt.toString())
                put("durationMs", (System.nanoTime() - startedNanos) / 1_000_000)
                put("signal", signal.toString())
                put("httpStatus", response.statusCode?.value() ?: if (response.isCommitted) 200 else null)
            })
        }
        if (requestId == null || attemptId == null) return@HttpHandler handled.contextWrite {
            it.delete(AttemptRef::class.java)
        }
        val attempt = AttemptRef(requestId, attemptId)
        handled.contextWrite { it.withAttempt(attempt) }
    }

    private fun HttpHeaders.singleId(name: String): String? = this[name]?.singleOrNull()?.takeIf(AttemptRef::validId)
}
