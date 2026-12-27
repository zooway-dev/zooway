package org.zooway.gateway.chat

import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.GeminiAction
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.ObjectMapper

// Only cross supplier boundaries for self-contained text. Unknown fields, provider-side state and tool history
// stay with the primary model. This extra structural scan runs only on a published mixed route.
private val plainTextFields = setOf("model", "messages", "input", "contents", "instructions", "system", "systemInstruction",
    "role", "type", "text", "content", "parts", "stream", "stream_options", "include_usage", "temperature", "top_p", "top_k",
    "max_tokens", "max_completion_tokens", "max_output_tokens", "generationConfig", "maxOutputTokens", "topP", "topK",
    "stop", "stop_sequences", "stopSequences", "seed", "frequency_penalty", "presence_penalty", "store")
private val plainTextTypes = setOf("text", "input_text", "output_text", "message")
private val plainTextRoles = setOf("system", "developer", "user", "assistant", "model")

internal class ChatRequestBody(
    @Volatile var bytes: ByteArray, val model: String, val nonStreaming: Boolean,
    val geminiAction: GeminiAction? = null, val requestedMaxOutputTokens: Long? = null,
    val requiredCapabilities: Set<String> = emptySet(), val usesExternalInput: Boolean = false, val webSearch: Boolean = false,
) {
    fun inputBytes(prefixBytes: Int): Long? = if (usesExternalInput) null else bytes.size.toLong() + prefixBytes

    fun allowsMixedText(mapper: ObjectMapper): Boolean {
        if (geminiAction == GeminiAction.COUNT || usesExternalInput || webSearch || requiredCapabilities.any { it != "systemInstruction" })
            return false
        mapper.createParser(bytes).use { parser ->
            while (parser.nextToken() != null) {
                if (parser.currentToken() != JsonToken.PROPERTY_NAME) continue
                val name = parser.currentName()
                if (name !in plainTextFields) return false
                when (name) {
                    "type" -> if (parser.nextToken() != JsonToken.VALUE_STRING || parser.getString() !in plainTextTypes) return false
                    "role" -> if (parser.nextToken() != JsonToken.VALUE_STRING || parser.getString() !in plainTextRoles) return false
                    "store" -> if (parser.nextToken() != JsonToken.VALUE_FALSE) return false
                }
            }
        }
        return true
    }

    companion object {
        fun scan(bytes: ByteArray, mapper: ObjectMapper, api: ChatApi, pathModel: String? = null,
                 action: GeminiAction? = null): ChatRequestBody = mapper.createParser(bytes).use { parser ->
            if (parser.nextToken() != JsonToken.START_OBJECT) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected a JSON object")
            var model: String? = null
            var nonStreaming = true
            var limit: Long? = null
            var completionLimit: Long? = null
            var webSearch = false
            val externalFields = mutableSetOf<String>()
            val features = mutableMapOf<String, Set<String>>()
            // Like Protocol's JSON tree, the last occurrence of a top-level field supplies its value.
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                val name = parser.currentName()
                val token = parser.nextToken()
                externalFields.remove(name)
                if (name == "tools") webSearch = false
                when (name) {
                    "model" -> model = if (token == JsonToken.VALUE_STRING) parser.getString() else null
                    "stream" -> nonStreaming = token == JsonToken.VALUE_FALSE || token == JsonToken.VALUE_NULL
                    api.topLevelOutputLimit -> limit = parser.positiveInteger()
                    "max_completion_tokens" -> if (api == ChatApi.CHAT_COMPLETIONS) completionLimit = parser.positiveInteger()
                    "generationConfig" -> if (api == ChatApi.GEMINI) {
                        val config = mutableSetOf<String>()
                        limit = parser.geminiOutputLimit(config)
                        features[name] = config
                    }
                    else -> requiredFeatures(api, name, parser, { webSearch = true }) { externalFields.add(name) }?.let { features[name] = it }
                }
                parser.skipChildren()
            }
            if (parser.currentToken() != JsonToken.END_OBJECT || parser.nextToken() != null) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected a single JSON object")
            }
            val publicModel = pathModel ?: model ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected a model string")
            ChatRequestBody(bytes, publicModel, if (action == null) nonStreaming else action != GeminiAction.STREAM,
                action, limit ?: completionLimit, features.values.flatten().toSet(), api == ChatApi.SYSTEM_ONE || externalFields.isNotEmpty(), webSearch)
        }

        private fun JsonParser.positiveInteger(): Long? =
            if (currentToken() == JsonToken.VALUE_NUMBER_INT) getString().toLongOrNull()?.takeIf { it > 0 } else null

        private fun JsonParser.geminiOutputLimit(features: MutableSet<String>): Long? {
            if (currentToken() != JsonToken.START_OBJECT) return null
            var limit: Long? = null
            while (nextToken() == JsonToken.PROPERTY_NAME) {
                val name = currentName()
                nextToken()
                if (name == "maxOutputTokens") limit = positiveInteger()
                if (currentToken() == JsonToken.START_OBJECT) when (name) {
                    "responseSchema", "responseJsonSchema" -> features.add("structuredOutput")
                    "thinkingConfig" -> if (thinkingEnabled()) features.add("thinking")
                }
                skipChildren()
            }
            return limit
        }
    }
}
