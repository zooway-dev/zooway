package org.zooway.protocol.llm.validation

import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.GeminiAction
import org.zooway.common.catalog.rewrite.AttemptRewrite
import org.zooway.common.delegation.PREPAID_MAX_OUTPUT_HEADER
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.llm.conversion.ConversationConversion
import org.zooway.protocol.llm.transport.ChatClient
import org.zooway.protocol.llm.transport.rejectedBeforeProvider
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.node.ObjectNode

/** Bound once per route. Only the delegated foreground path marks a failure as not dispatched. */
internal class ChatRequestValidator(
    private val endpoint: UpstreamEndpoint,
    private val client: ChatClient,
    private val profiles: RequestProfiles,
    private val providerProfile: String?,
    private val prepaid: BoundPrepaidChat,
    private val conversion: ConversationConversion?,
) {
    private val allowsPrepaidHeaders = client.supportsPrepaidHeaders(endpoint)
    private val compatibility = client.compatibility(endpoint)
    private val nativeClientHints = conversion == null && prepaid.supportsNativeClientHints
    val meteredSearch = conversion == null && client.supportsMeteredSearch && prepaid.supportsMeteredSearch

    fun prepare(request: ObjectNode, publicModel: String?, applyCompat: Boolean, headers: HttpHeaders,
                systemPrompt: String?, rewrite: AttemptRewrite? = null): ObjectNode = try {
        if (!allowsPrepaidHeaders && headers.containsHeader(PREPAID_MAX_OUTPUT_HEADER)) {
            throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Prepaid endpoint uses nonstandard Messages headers")
        }
        val outbound = if (conversion == null) request else {
            conversion.validateHeaders(headers)
            conversion.inbound.prepareStateless(request)
            profiles.preparePrepaid(request, conversion.inbound, headers, endpoint.id, foreground = true)
            profiles.validate(request, conversion.inbound, publicModel, endpoint, null)
            conversion.request(request, headers.getFirst(GeminiAction.HEADER), publicModel ?: endpoint.outboundModel, systemPrompt)
        }
        if (conversion?.usesProviderFormat != true) {
            validate(outbound, publicModel, applyCompat, headers, systemPrompt.takeIf { conversion == null }, rewrite)
        }
        outbound
    } catch (failure: ResponseStatusException) {
        throw rejectedBeforeProvider(headers, failure)
    }

    /** Batch rows and probes also validate native requests without the conversion or dispatch step. */
    fun validate(request: ObjectNode, publicModel: String?, applyCompat: Boolean, headers: HttpHeaders?, systemPrompt: String?,
                 rewrite: AttemptRewrite? = null) {
        val funded = headers?.containsHeader(PREPAID_MAX_OUTPUT_HEADER) == true
        val body = rewrite?.body
        if (body != null) {
            val needsSwitch = funded && prepaid.needsThinkingSwitch(request)
            applyRule { body.strip(request) }
            if (needsSwitch && !request.has("enable_thinking"))
                rejectPrepaid("Removing the thinking off switch could exceed the funded output limit")
        }
        client.api.prepareStateless(request)
        if (headers != null) preparePrepaid(request, headers)
        val reasoningLimit = if (funded) prepaid.prepaidReasoningLimit(request, client.api) else null
        val streamUsage = client.includeUsage(request, endpoint.requestStreamUsage ?: (conversion != null || funded))
        val transform = compatibility.takeIf { applyCompat }
        val adapt: (() -> Unit)? = if (!streamUsage && transform == null && systemPrompt == null && reasoningLimit == null && body == null) null else {
            {
                if (streamUsage || transform != null) client.adapt(request, streamUsage, transform)
                reasoningLimit?.applyTo(request)
                if (systemPrompt != null) prependSystemPrompt(client.api, request, systemPrompt, headers?.getFirst(GeminiAction.HEADER))
                if (body != null) {
                    // Finish validating built-in rewrites before adding any administrator-owned fields.
                    if (transform != null && headers != null) preparePrepaid(request, headers)
                    applyRule { body.inject(request, rewrite.values, rewrite.maxOutputTokens) }
                    if (client.api == ChatApi.RESPONSES && (!request.path("store").isBoolean || request.path("store").booleanValue()))
                        throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Responses requires store=false")
                    if (funded) {
                        // The rewritten request may enable thinking or make a previously valid budget too large.
                        // Recompute from the smaller cap. Reapplying the original limit could undo the rule.
                        reasoningLimit?.verifyThinking(request)
                        prepaid.prepaidReasoningLimit(request, client.api, rewritten = true)?.applyTo(request)
                    }
                }
            }
        }
        profiles.validate(request, client.api, publicModel, endpoint, providerProfile, adapt, checkPublication = conversion == null,
            compat = transform, recheckNative = body != null)
        // A field rewrite can change the output cap. Enforce it on the final wire body.
        if (headers != null && body != null) profiles.verifyRewrittenOutput(request, client.api, headers)
        else if (headers != null && transform != null) preparePrepaid(request, headers)
    }

    private inline fun applyRule(action: () -> Unit) {
        try {
            action()
        } catch (_: IllegalArgumentException) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Cannot apply outbound body rewrite to this request")
        }
    }

    private fun preparePrepaid(request: ObjectNode, headers: HttpHeaders) =
        profiles.preparePrepaid(request, client.api, headers, endpoint.id, foreground = true,
            nativeClientHints = nativeClientHints, meteredSearch = meteredSearch)
}
