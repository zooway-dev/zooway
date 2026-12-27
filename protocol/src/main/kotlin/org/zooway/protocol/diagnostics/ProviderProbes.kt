package org.zooway.protocol.diagnostics

import org.zooway.common.i18n.UiLanguage
import org.zooway.common.catalog.CatalogRefresh
import org.zooway.common.catalog.AzureBinding
import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.common.delegation.PROBE_OUTPUT_TOKENS
import org.zooway.common.delegation.ProbeDelegation
import org.zooway.common.delegation.ProbeTarget
import org.zooway.common.delegation.ProviderDiscoveryTarget
import org.zooway.common.media.MediaApi
import org.zooway.common.observability.AttemptRef
import org.zooway.protocol.catalog.factory.ProviderTransportFactory
import org.zooway.protocol.llm.transport.PrepaidRequestRejected
import org.zooway.protocol.llm.validation.RequestProfileRejection
import org.zooway.protocol.media.MediaProtocol
import java.time.Instant
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

@Component
class ProviderProbes internal constructor(private val registry: DiagnosticEndpointLookup, private val mapper: ObjectMapper,
                                         private val discovery: ProviderDiscovery, private val mediaProtocol: MediaProtocol,
                                         private val catalogs: CatalogRefresh,
                                         private val transports: List<ProviderTransportFactory>) : ProbeDelegation {
    override fun presetCredentials(): ObjectNode = mapper.createObjectNode().apply {
        for ((id, configured) in registry.presetCredentials()) putObject(id).put("configured", configured)
    }

    override fun syncForTrial(revision: Long) = catalogs.syncForTrial(revision)

    override fun azureIdentities(host: String): ObjectNode = mapper.createObjectNode().apply {
        val aliases = putArray("aliases")
        if (AzureBinding.validHost(host))
            transports.singleOrNull { it.catalogMode == AzureBinding.MODE }?.identities(host)?.forEach { aliases.add(it) }
    }

    override fun discover(target: ProviderDiscoveryTarget, language: UiLanguage) = discovery.discover(target, language)

    override fun plan(target: ProbeTarget, language: UiLanguage): ObjectNode {
        val media = MediaApi.entries.firstOrNull { it.id == target.protocol }
        if (media != null) {
            val (revision, endpoint) = registry.diagnosticMedia(target.endpointId, media.id)
                ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, language.text("probe.unsupportedMedia"))
            return mediaProbePlan(mapper, revision, endpoint, mediaProtocol.handler(media), target.mediaLimits, transports, language)
        }
        val api = ChatApi.entries.firstOrNull { it.profile == target.protocol && it != ChatApi.SYSTEM_ONE }
            ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, language.text("probe.unsupported"))
        val (revision, route) = registry.diagnostic(target.endpointId, api)
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, language.text("probe.unsupportedEndpoint"))
        val fields = probeCases(api, registry.diagnosticTransport(route.endpoint.providerId))
        val plan = mapper.createObjectNode().put("catalogRevision", revision).put("endpointId", target.endpointId)
            .put("protocol", target.protocol).put("probedAt", Instant.now().toString())
        plan.set("appliedCompat", mapper.valueToTree(route.endpoint.compat ?: RuntimeCatalog.Compat(emptyList(), emptyList(), false)))
        val cases = plan.putArray("cases")
        var input = 0L
        var output = 0L
        for (field in fields) {
            val prompt = when (if (field == "tool_choice.function") "tools" else probeCapability(field)) {
                "tools" -> "Call the ping function."
                "vision" -> "Name the dominant color in the image using one English word."
                "systemInstruction" -> "Follow the system instruction."
                "structuredOutput" -> "Return JSON conforming to the provided schema."
                else -> "Reply with JSON {\"ok\":true}."
            }
            val limit = if (field == "base_liveness") 16 else PROBE_OUTPUT_TOKENS
            val body = diagnosticBody(mapper, api, prompt, limit, setOf(field), language)
            input += mapper.writeValueAsBytes(body).size + 128L
            output += limit
            cases.addObject().put("field", field).put("stream", field == "stream_options.include_usage").set("body", body)
        }
        val sample = plan.putObject("estimate").put("region", transports.probeRegion(route.endpoint.baseUrl.host))
        sample.put("calls", fields.size).put("spec", language.text("probe.chatSpec"))
        sample.putObject("usage").put("status", "consistent").put("inputTokens", input)
            .put("cacheHitTokens", 0).put("cacheMissTokens", input).put("outputTokens", output)
            .put("totalTokens", input + output).put("cacheWriteTokens", 0).put("cacheWrite1hTokens", 0)
        return plan
    }

}

internal fun probeCases(api: ChatApi, provider: ProviderTransportFactory): List<String> {
    if (api != ChatApi.CHAT_COMPLETIONS) return nativeProbeCases.getValue(api)
    val tools = if (provider.probeToolChoiceSeparately) listOf("tools", "tool_choice.function") else listOf("tools / tool_choice")
    return listOf("base_liveness", "stream_options.include_usage") + tools + listOf("response_format.json_schema",
        "max_completion_tokens", "role: developer", "reasoning_effort", "prompt_caching", "image_url")
}

/** A local policy can prevent a test. Only a provider response can establish support. */
internal fun localProbeRejection(mapper: ObjectMapper, field: String?, failure: ResponseStatusException,
                                 attempt: AttemptRef, started: Long): ObjectNode? {
    if (field == null || field == "base_liveness") return null
    val reason = (if (failure is PrepaidRequestRejected) failure.cause else failure) as? RequestProfileRejection ?: return null
    val result = mapper.createObjectNode().put("notDispatched", true).put("httpStatus", reason.statusCode.value())
        .put("requestId", attempt.requestId())
    val verdict = result.putObject("verdict").put("field", field).put("label", field).put("status", "blocked")
        .put("localProfile", reason.profile).put("detail", reason.reason)
        .put("httpStatus", reason.statusCode.value()).put("latencyMs", (System.nanoTime() - started) / 1_000_000)
        .put("attemptId", attempt.attemptId()).putNull("providerRequestId")
    probeCapability(field)?.let { verdict.put("capability", it) }
    return result
}

internal fun probeVerdict(mapper: ObjectMapper, api: ChatApi, field: String, result: ObjectNode,
                          language: UiLanguage = UiLanguage.ZH_CN): ObjectNode {
    val ok = result.path("ok").asBoolean(false)
    val preview = result.path("bodyText").asString("")
    val reply = if (field != "stream_options.include_usage") try { mapper.readTree(preview) } catch (_: tools.jackson.core.JacksonException) { null } else null
    val message = reply?.path("choices")?.firstOrNull()?.path("message")
    val observed = when (field) {
        "base_liveness" -> ok
        "tools", "tool_choice.function", "tools / tool_choice" ->
            message?.path("tool_calls")?.any { it.path("function").path("name").asString("") == "ping" } == true
        "stream_options.include_usage" -> result.path("usage").hasNonNull("completionTokens")
        "prompt_caching" -> result.path("usage").hasNonNull("cachedTokens")
        "reasoning_effort" -> message?.hasNonNull("reasoning_content") == true ||
            (reply?.path("usage")?.path("completion_tokens_details")?.path("reasoning_tokens")?.asLong(0) ?: 0) > 0
        // A 2xx response cannot prove whether a provider internally honored these parameters.
        else -> nativeProbeObserved(api, field, reply, mapper)
    }
    val status = when { !ok -> "fail"; observed -> "pass"; else -> "ignored" }
    val detail = when {
        !ok -> preview.take(2048)
        observed -> language.text("probe.observed")
        else -> language.text("probe.notObserved")
    }
    val report = mapper.createObjectNode().put("field", field).put("label", field).put("status", status).put("detail", detail)
    probeCapability(field)?.let { name ->
        report.put("capability", name)
        if (ok && observed) report.put("supported", true)
        if (result.path("httpStatus").asInt() in setOf(400, 422) && fieldRejected(field, reply)) report.put("supported", false)
    }
    report.set("httpStatus", result.get("httpStatus"))
    report.set("latencyMs", result.get("durationMs"))
    report.set("providerRequestId", result.get("providerRequestId"))
    report.set("attemptId", result.get("attemptId"))
    val suggestion = when (field) {
        "stream_options.include_usage" -> "strip" to "stream_options"
        "max_completion_tokens" -> "rewrite" to "max_completion_tokens -> max_tokens"
        "role: developer" -> "rewrite" to "role: developer -> system"
        "response_format.json_schema" -> "rewrite" to "response_format"
        "reasoning_effort" -> "strip" to "reasoning_effort"
        else -> null
    }
    if (result.path("httpStatus").asInt() in setOf(400, 422) && suggestion != null)
        report.putObject("suggestion").put("type", suggestion.first).put("field", suggestion.second).put("desc", suggestion.second)
    return report
}
