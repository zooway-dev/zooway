package org.zooway.protocol.provider.bailian

import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.llm.validation.PrepaidChatLimit
import org.zooway.protocol.llm.validation.PrepaidChatPolicy
import org.zooway.protocol.llm.validation.RequestFormat
import org.zooway.protocol.llm.validation.RequestFormatProvider
import org.zooway.protocol.llm.validation.independentMedia
import org.zooway.protocol.llm.validation.rejectPrepaid
import org.zooway.protocol.llm.validation.thinkingBudget
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

// The Messages contract specifies the model IDs for which max_tokens covers BOTH thinking and the answer.
// https://help.aliyun.com/zh/model-studio/anthropic-api-messages
private val bailianCombinedMessages = setOf("qwen4-max", "qwen3.8-max", "qwen3.8-flash", "deepseek-v4.1-flash",
    "deepseek-v4-pro", "deepseek-v4-pro-0813", "deepseek-v4-flash-0731", "glm-5.3")

// Model Studio documents max_completion_tokens for these Chat models. Unlisted endpoints can still serve ordinary text.
// https://help.aliyun.com/zh/model-studio/qwen-api-via-openai-chat-completions/
private val bailianCombinedChat = bailianCombinedMessages + setOf("qwen3.8-max-0902", "qwen3.8-max-2026-09-02",
    "qwen3.7-max", "qwen3.7-max-2026-05-20", "qwen3.7-max-2026-06-08", "qwen3.7-plus", "qwen3.7-plus-2026-05-26",
    "qwen3.7-flash", "qwen3.7-flash-2026-07-15", "qwen3.6-plus", "qwen3.6-plus-2026-04-02", "qwen3.6-flash",
    "qwen3.6-flash-2026-04-16", "qwen3.5-plus", "qwen3.5-plus-2026-04-20", "qwen3.5-plus-2026-02-15",
    "qwen3.5-flash", "qwen3.5-flash-2026-02-23", "deepseek-v4.1-flash-1017", "kimi-k2.5", "kimi-k2.6", "kimi-k2.7-code",
    "kimi-k3", "kimi-k3.1-pro", "glm-5.2", "glm-5.2-fast-preview", "glm-5.1", "glm-5",
    "ZHIPU/GLM-5.3", "ZHIPU/GLM-5.3-Flash", "ZHIPU/GLM-5.3-FlashX", "ZHIPU/GLM-5.2", "ZHIPU/GLM-5.1",
    "ZHIPU/GLM-5", "MiniMax-M2.5", "MiniMax/MiniMax-M4", "MiniMax/MiniMax-M3.1-Flash", "MiniMax/MiniMax-M3")

// These documented hybrid models can honor an answer-only limit with thinking explicitly disabled.
// https://help.aliyun.com/zh/model-studio/deep-thinking
private val bailianDefaultOff = setOf("qwen-plus", "qwen-plus-latest", "qwen-plus-2025-04-28", "qwen-flash",
    "qwen-flash-2025-07-28", "qwen3-vl-plus")
private val bailianSwitchable = bailianDefaultOff + setOf("qwen4-35b-a3b", "qwen3.8-27b", "qwen3.8-omni-flash")
private val bailianAlwaysThinking = setOf("kimi-k2.7-code", "MiniMax-M2.5", "glm-5.3")

@Component
internal class BailianPrepaidPolicy : PrepaidChatPolicy, RequestFormatProvider {
    override val formats = listOf(RequestFormat("bailian-public-inputs", ::bailianPublicInputs))
    override val priority = 3
    override fun matches(endpoint: UpstreamEndpoint, profile: String?) =
        endpoint.isBailian || profile == "bailian-chat" || profile == "bailian-messages"
    override fun supportsNativeClientHints(endpoint: UpstreamEndpoint) = endpoint.isBailianQwenFlash
    override fun supportsMeteredSearch(endpoint: UpstreamEndpoint) = endpoint.isBailianQwenFlash
    override fun alwaysLimitChat(endpoint: UpstreamEndpoint) =
        endpoint.outboundModel == "qwen3.8-flash" || endpoint.outboundModel == "deepseek-v4.1-flash"
    override val limitStructuredChat = true
    override val acceptsEnableThinking = true

    override fun chatLimit(endpoint: UpstreamEndpoint, body: ObjectNode, limit: Long): PrepaidChatLimit {
        val model = endpoint.outboundModel
        if (model in bailianCombinedChat) return PrepaidChatLimit("max_completion_tokens", limit)
        if (!body.has("reasoning_effort") && model in bailianSwitchable && !body.path("enable_thinking").asBoolean(true))
            return PrepaidChatLimit("max_tokens", limit, needsThinkingOff = true)
        if (body.hasNonNull("response_format") && !body.has("enable_thinking") && !body.has("reasoning_effort") && model in bailianDefaultOff)
            return PrepaidChatLimit("max_tokens", limit)
        rejectPrepaid("This Bailian Chat model has no verified combined output limit; use a supported model or disable thinking on a hybrid model")
    }

    override fun checkMessagesThinking(endpoint: UpstreamEndpoint, thinking: JsonNode, limit: Long) {
        val model = endpoint.outboundModel
        val mode = thinking.path("type").asString()
        if (mode == "disabled") {
            if (model in bailianAlwaysThinking || model !in bailianSwitchable && model !in bailianCombinedChat)
                rejectPrepaid("This Bailian Messages model has no verified way to disable thinking")
            return
        }
        val budget = thinkingBudget(thinking, limit)
        // Qwen3.8 Flash counts reasoning and answer together even when the client delegates the effort.
        if (mode == "adaptive" && endpoint.isBailianQwenFlash) return
        if (mode != "enabled" || model !in bailianCombinedMessages && !(model == "glm-5.2" && budget == null))
            rejectPrepaid("This Bailian Messages model or thinking mode has no verified combined output limit")
    }
}

private fun bailianPublicInputs(request: JsonNode): Boolean {
    val groups = ArrayDeque<JsonNode>()
    request.get("tools")?.takeIf { it.isArray }?.let(groups::addLast)
    while (groups.isNotEmpty()) {
        for (tool in groups.removeLast()) {
            when (tool.path("type").asString("")) {
                "namespace" -> tool.get("tools")?.takeIf { it.isArray }?.let(groups::addLast)
                "file_search" -> return false // The vector store belongs to the shared provider workspace.
                "code_interpreter" -> {
                    val container = tool.get("container") ?: continue
                    if (!container.isNull && container.asString("") != "auto" &&
                        (container.path("type").asString("") != "auto" || container.hasNonNull("file_ids"))) return false
                }
            }
        }
    }
    return independentMedia(request, inlineOnly = false)
}
