package org.zooway.protocol.provider.deepseek

import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.llm.validation.PrepaidChatLimit
import org.zooway.protocol.llm.validation.PrepaidChatPolicy
import org.zooway.protocol.llm.validation.rejectPrepaid
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

@Component
internal class DeepSeekPrepaidPolicy : PrepaidChatPolicy {
    override val priority = 2
    override fun matches(endpoint: UpstreamEndpoint, profile: String?) =
        endpoint.providerId == DEEPSEEK_OFFICIAL || profile == "deepseek-chat"
    override fun alwaysLimitChat(endpoint: UpstreamEndpoint) = endpoint.outboundModel == "deepseek-flash"
    override val acceptsChatThinking = true
    override fun chatLimit(endpoint: UpstreamEndpoint, body: ObjectNode, limit: Long) = PrepaidChatLimit("max_tokens", limit)

    override fun checkMessagesThinking(endpoint: UpstreamEndpoint, thinking: JsonNode, limit: Long) {
        // DeepSeek's Anthropic adapter can raise max_tokens for thinking-mode agent requests.
        // https://api-docs.deepseek.com/guides/anthropic_api
        if (thinking.path("type").asString() != "disabled")
            rejectPrepaid("DeepSeek Messages may exceed max_tokens in thinking mode; use prepaid Chat Completions or disable thinking")
    }
}
