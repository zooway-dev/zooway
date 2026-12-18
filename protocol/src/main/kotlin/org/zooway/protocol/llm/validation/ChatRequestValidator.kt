package org.zooway.protocol.llm.validation

import org.zooway.common.catalog.GeminiAction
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
                systemPrompt: String?): ObjectNode = try {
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
            validate(outbound, publicModel, applyCompat, headers, systemPrompt.takeIf { conversion == null })
        }
        outbound
    } catch (failure: ResponseStatusException) {
        throw rejectedBeforeProvider(headers, failure)
    }

    /** Batch rows and probes also validate native requests without the conversion or dispatch step. */
    fun validate(request: ObjectNode, publicModel: String?, applyCompat: Boolean, headers: HttpHeaders?, systemPrompt: String?) {
        client.api.prepareStateless(request)
        if (headers != null) preparePrepaid(request, headers)
        val funded = headers?.containsHeader(PREPAID_MAX_OUTPUT_HEADER) == true
        val reasoningLimit = if (funded) prepaid.prepaidReasoningLimit(request, client.api) else null
        val streamUsage = client.includeUsage(request, endpoint.requestStreamUsage ?: (conversion != null || funded))
        val transform = compatibility.takeIf { applyCompat }
        val adapt: (() -> Unit)? = if (!streamUsage && transform == null && systemPrompt == null && reasoningLimit == null) null else {
            {
                if (streamUsage || transform != null) client.adapt(request, streamUsage, transform)
                reasoningLimit?.applyTo(request)
                if (systemPrompt != null) prependSystemPrompt(client.api, request, systemPrompt, headers?.getFirst(GeminiAction.HEADER))
            }
        }
        profiles.validate(request, client.api, publicModel, endpoint, providerProfile, adapt, checkPublication = conversion == null,
            compat = transform)
        // A field rewrite can change the output cap. Enforce it on the final wire body.
        if (headers != null && transform != null) preparePrepaid(request, headers)
    }

    private fun preparePrepaid(request: ObjectNode, headers: HttpHeaders) =
        profiles.preparePrepaid(request, client.api, headers, endpoint.id, foreground = true,
            nativeClientHints = nativeClientHints, meteredSearch = meteredSearch)
}
