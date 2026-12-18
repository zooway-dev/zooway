package org.zooway.protocol.llm.conversion

import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.GeminiAction
import org.zooway.common.delegation.ALLOW_CONVERSION_HEADER
import org.zooway.protocol.transport.STANDARD_MESSAGES_VERSION
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

internal val conversionApis = setOf(ChatApi.CHAT_COMPLETIONS, ChatApi.RESPONSES, ChatApi.MESSAGES, ChatApi.GEMINI)

internal class MissingMessagesOutputLimit : ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
    "Messages requires an output limit. Configure maxOutputTokens for the model or supply a request limit.")

/** A supplier representation that can read and write the shared conversation model. */
internal interface ProviderConversationFormat {
    fun request(conversation: Conversation): ObjectNode
    fun reply(body: ObjectNode, model: String, id: String, created: Long): Reply
}

/** Defined only for a configured inbound -> native pair on this particular endpoint. */
internal class ConversationConversion(val inbound: ChatApi, val nativeProtocol: String, val mapper: ObjectMapper,
                                      private val modelMaxOutput: Long?, private val providerFormat: ProviderConversationFormat?) {
    val native = conversionApis.firstOrNull { it.profile == nativeProtocol }
    val usesProviderFormat = providerFormat != null
    init { require(inbound != native && inbound in conversionApis && (usesProviderFormat || native != null)) }

    fun validateHeaders(headers: HttpHeaders) {
        // The delegating Gateway may not yet have installed the same revision.
        if (headers[ALLOW_CONVERSION_HEADER]?.singleOrNull() != "true") {
            throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "This delegation requires a native endpoint")
        }
        if (inbound == ChatApi.MESSAGES && (headers.containsHeader("anthropic-beta") ||
                headers.getFirst("anthropic-version")?.let { it != STANDARD_MESSAGES_VERSION } == true)) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Protocol conversion requires standard Messages headers")
        }
    }

    fun wireHeaders(request: ObjectNode, headers: HttpHeaders): HttpHeaders {
        if (native != ChatApi.GEMINI) return headers
        return HttpHeaders().also {
            it.putAll(headers)
            it.set(GeminiAction.HEADER, if (request.path("stream").asBoolean(false)) GeminiAction.STREAM.wire else GeminiAction.GENERATE.wire)
        }
    }

    fun sourceStreaming(request: ObjectNode, headers: HttpHeaders): Boolean =
        usesProviderFormat && streaming(request, headers.getFirst(GeminiAction.HEADER))

    private fun streaming(request: ObjectNode, action: String?) =
        if (inbound == ChatApi.GEMINI) action == GeminiAction.STREAM.wire else request.path("stream").asBoolean(false)

    fun request(input: ObjectNode, geminiAction: String?, model: String, systemPrompt: String? = null): ObjectNode {
        if (inbound == ChatApi.GEMINI && geminiAction !in setOf(GeminiAction.GENERATE.wire, GeminiAction.STREAM.wire))
            reject("Gemini action")
        val conversation = ConversationInput(inbound, mapper).read(input)
        if (systemPrompt != null) conversation.turns.add(0, Turn("system", listOf(Part.Text(systemPrompt))))
        providerFormat?.let { return it.request(conversation) }
        if (native == ChatApi.MESSAGES && conversation.maxOutput == null) {
            val maximum = modelMaxOutput?.takeIf { it > 0 } ?: throw MissingMessagesOutputLimit()
            conversation.maxOutput = nodes.numberNode(maximum)
        }
        return conversation.toWire(checkNotNull(native), model, streaming(input, geminiAction))
    }

    fun reply(body: ObjectNode, model: String, id: String, created: Long): Reply =
        providerFormat?.reply(body, model, id, created) ?: nativeReply(checkNotNull(native), mapper, body, model, id, created)
}
