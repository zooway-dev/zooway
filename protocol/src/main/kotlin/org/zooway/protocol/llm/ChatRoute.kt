package org.zooway.protocol.llm

import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.GeminiAction
import org.zooway.common.catalog.rewrite.AttemptRewrite
import org.zooway.common.catalog.rewrite.REWRITE_REVISION_HEADER
import org.zooway.common.catalog.rewrite.RewritePlan
import org.zooway.common.catalog.rewrite.RewriteValues
import org.zooway.common.observability.AttemptRef
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.llm.conversion.ConversationConversion
import org.zooway.protocol.llm.transport.ChatClient
import org.zooway.protocol.llm.transport.ChatExecution
import org.zooway.protocol.llm.transport.ChatWire
import org.zooway.protocol.llm.transport.NativeChatClient
import org.zooway.protocol.llm.transport.captureInput
import org.zooway.protocol.llm.transport.rejectedBeforeProvider
import org.zooway.protocol.llm.usage.ChatUsageFormat
import org.zooway.protocol.llm.usage.ProviderInspection
import org.zooway.protocol.llm.validation.BoundPrepaidChat
import org.zooway.protocol.llm.validation.ChatRequestValidator
import org.zooway.protocol.llm.validation.RequestProfiles
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono
import tools.jackson.databind.node.ObjectNode

internal class BoundRewrite(val plan: RewritePlan, val revision: Long, val maxOutputTokens: Long?)

internal interface ChatRouteLookup {
    operator fun get(id: String?, api: ChatApi): ChatRoute?
    fun mixedRoute(id: String, api: ChatApi, name: String, revision: Long, limit: Long?): ChatRoute?
    fun systemPrompt(versions: String?): String?
}

class ChatRoute internal constructor(
    internal val endpoint: UpstreamEndpoint,
    private val client: ChatClient,
    internal val format: ChatUsageFormat,
    internal val profiles: RequestProfiles,
    private val providerProfile: String?,
    private val wire: ChatWire,
    private val prepaid: BoundPrepaidChat,
    private val conversion: ConversationConversion? = null,
    private val rewrite: BoundRewrite? = null,
) {
    private val validator = ChatRequestValidator(endpoint, client, profiles, providerProfile, prepaid, conversion)

    internal fun withConversion(pair: ConversationConversion) =
        ChatRoute(endpoint, client, format, profiles, providerProfile, wire, prepaid, pair, rewrite)

    private fun attemptRewrite(headers: HttpHeaders, attempt: AttemptRef, publicModel: String?,
                               inspection: ProviderInspection?): AttemptRewrite? {
        // Neither an old slot mapping nor a newly removed policy may be used by a differently versioned peer.
        val supplied = headers[REWRITE_REVISION_HEADER]
        if (rewrite == null && supplied == null) return null
        if (headers.getFirst(GeminiAction.HEADER) == GeminiAction.COUNT.wire || inspection?.applyCompat == false) return null
        if (rewrite == null || inspection == null && supplied?.singleOrNull()?.toLongOrNull() != rewrite.revision) {
            throw rejectedBeforeProvider(headers,
                ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Outbound configuration is refreshing"))
        }
        return AttemptRewrite(rewrite.plan.body, rewrite.plan.headers,
            RewriteValues(attempt, publicModel ?: endpoint.outboundModel), rewrite.maxOutputTokens)
    }

    internal fun validate(request: ObjectNode, publicModel: String?, applyCompat: Boolean = true, headers: HttpHeaders? = null,
                          systemPrompt: String? = null) =
        validator.validate(request, publicModel, applyCompat, headers, systemPrompt)

    fun execute(
        request: ObjectNode, downstream: ServerHttpResponse, attempt: AttemptRef, expiresAt: Long,
        headers: HttpHeaders, publicModel: String?, inspection: ProviderInspection? = null, systemPrompt: String? = null,
    ): Mono<Void> {
        val input = captureInput(request, headers)
        val applyCompat = inspection?.applyCompat != false
        val hideUsage = conversion == null && publicModel != null && applyCompat && client.hideUsageFrame(request, endpoint)
        val rules = attemptRewrite(headers, attempt, publicModel, inspection)
        val outbound = validator.prepare(request, publicModel, applyCompat, headers, systemPrompt, rules)
        val execution = ChatExecution(endpoint, attempt, expiresAt, conversion?.wireHeaders(request, headers) ?: headers,
            format, publicModel, conversion?.inbound ?: client.api, inspection, conversion,
            conversion?.sourceStreaming(request, headers) == true, hideUsage, input, validator.meteredSearch, rules)
        return if (client is NativeChatClient) client.execute(outbound, downstream, execution, wire)
               else client.execute(outbound, downstream, execution)
    }
}
