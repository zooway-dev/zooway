package org.zooway.protocol.diagnostics

import org.zooway.common.delegation.DIAGNOSTIC_PROMPT_LIMIT
import org.zooway.common.i18n.UiLanguage
import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.GeminiAction
import org.zooway.common.delegation.DiagnosticCall
import org.zooway.common.delegation.DiagnosticDelegation
import org.zooway.common.delegation.PREPAID_MAX_OUTPUT_HEADER
import org.zooway.common.observability.AttemptRef
import org.zooway.common.observability.context.withAttempt
import org.zooway.protocol.llm.transport.PrepaidRequestRejected
import org.zooway.protocol.llm.usage.ProviderInspection
import java.io.ByteArrayOutputStream
import org.reactivestreams.Publisher
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.server.reactive.AbstractServerHttpResponse
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

@Component
class ProviderDiagnostics internal constructor(private val registry: DiagnosticEndpointLookup, private val mapper: ObjectMapper) : DiagnosticDelegation {
    override fun prepare(call: DiagnosticCall, language: UiLanguage): ObjectNode {
        val api = ChatApi.entries.firstOrNull { it.profile == call.protocol } ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST)
        if (call.prompt.length > DIAGNOSTIC_PROMPT_LIMIT) throw ResponseStatusException(HttpStatus.BAD_REQUEST, language.text("probe.promptLimit"))
        val body = call.body?.deepCopy() ?: diagnosticBody(mapper, api, call.prompt, 128, call.features, language)
        if (api != ChatApi.GEMINI) body.put("model", call.publicModel).put("stream", call.stream)
        return body
    }
    override fun execute(call: DiagnosticCall, attempt: AttemptRef, deadline: Long, language: UiLanguage): Mono<ObjectNode> = Mono.defer {
        val api = ChatApi.entries.firstOrNull { it.profile == call.protocol } ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, language.text("probe.unsupported"))
        val route = registry.diagnostic(call.endpointId, api)?.second ?: throw PrepaidRequestRejected(
            ResponseStatusException(HttpStatus.NOT_FOUND, language.text("probe.unsupportedEndpoint")))
        val inspection = ProviderInspection(call.applyCompatTransform)
        val response = PreviewResponse()
        val headers = HttpHeaders()
        val started = System.nanoTime()
        val request = prepare(call, language)
        call.maxOutputTokens?.let { headers.set(PREPAID_MAX_OUTPUT_HEADER, it.toString()) }
        if (api == ChatApi.GEMINI) headers.set(GeminiAction.HEADER, if (call.stream) GeminiAction.STREAM.wire else GeminiAction.GENERATE.wire)
        else {
            request.put("model", call.publicModel)
            request.put("stream", call.stream)
        }
        val prefix = try { registry.systemPrompt(call.systemPromptVersions) }
            catch (failure: ResponseStatusException) { throw PrepaidRequestRejected(failure) }
        val sent = try {
            route.execute(request, response, attempt, deadline, headers, call.publicModel, inspection, prefix)
        } catch (failure: ResponseStatusException) {
            val rejected = localProbeRejection(mapper, call.probeField, failure, attempt, started) ?: throw failure
            return@defer Mono.just(rejected)
        }
        sent
            .then(Mono.fromSupplier {
                val fact = inspection.finished
                val status = response.statusCode?.value() ?: 200
                val counts = fact?.get("reconciliation") as? ObjectNode
                val result = mapper.createObjectNode()
                    .put("ok", status in 200..299 && fact?.get("reason") != "upstream_error").put("httpStatus", status)
                    .put("requestId", attempt.requestId()).put("traceId", attempt.requestId()).put("attemptId", attempt.attemptId())
                    .put("endpointId", route.endpoint.id).put("providerId", route.endpoint.providerId)
                    .put("providerRequestId", fact?.get("providerRequestId") as? String)
                    .put("durationMs", (System.nanoTime() - started) / 1_000_000)
                    .put("ttftMs", fact?.get("ttftMs") as? Long ?: -1L).put("bodyText", response.preview())
                    .put("bodyTruncated", response.truncated)
                result.set("outboundBody", inspection.outboundBody)
                result.set("outboundHeaders", mapper.valueToTree(inspection.outboundHeaders))
                if (counts != null && counts.path("status").asString() != "unknown") {
                    val usage = result.putObject("usage")
                    usage.put("promptTokens", counts.path("inputTokens").asLong(-1))
                    usage.put("cachedTokens", counts.path("cacheHitTokens").asLong(-1))
                    usage.put("completionTokens", counts.path("outputTokens").asLong(-1))
                }
                call.probeField?.let { result.set("verdict", probeVerdict(mapper, api, it, result, language)) }
                result
            })
    }.onErrorResume(PrepaidRequestRejected::class.java) { rejection ->
        // The wallet can release the hold only when Protocol confirms that no provider POST was sent.
        Mono.just(mapper.createObjectNode().put("notDispatched", true).put("httpStatus", rejection.statusCode.value()))
    }.contextWrite { it.withAttempt(attempt) }
}

/** A probe consumes the entire execution for correct accounting and keeps a bounded preview for the browser. */
private class PreviewResponse : AbstractServerHttpResponse(DefaultDataBufferFactory.sharedInstance) {
    private val bytes = ByteArrayOutputStream()
    var truncated = false
        private set
    fun preview() = bytes.toString(Charsets.UTF_8)
    override fun applyHeaders() = Unit
    override fun applyCookies() = Unit
    override fun applyStatusCode() = Unit
    override fun <T : Any> getNativeResponse(): T = throw UnsupportedOperationException()
    override fun writeWithInternal(body: Publisher<out DataBuffer>): Mono<Void> = Flux.from(body).doOnNext { buffer ->
        try {
            val count = minOf(65536 - bytes.size(), buffer.readableByteCount())
            truncated = truncated || count < buffer.readableByteCount()
            if (count > 0) bytes.write(ByteArray(count).also { buffer.read(it) })
        } finally { DataBufferUtils.release(buffer) }
    }.then()
    override fun writeAndFlushWithInternal(body: Publisher<out Publisher<out DataBuffer>>): Mono<Void> =
        writeWithInternal(Flux.from(body).concatMap { it })
}
