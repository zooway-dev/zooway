package org.zooway.protocol.llm.validation

import org.zooway.common.catalog.ChatApi
import org.zooway.protocol.catalog.UpstreamEndpoint
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/** Apply the verified total-output ceiling after endpoint field rewrites and before supplier validation. */
internal class PrepaidChatLimit(private val field: String, private val tokens: Long, private val needsThinkingOff: Boolean = false) {
    fun verifyThinking(request: ObjectNode) {
        if (needsThinkingOff && request.path("enable_thinking").asBoolean(true))
            rejectPrepaid("This prepaid endpoint must forward enable_thinking=false unchanged")
    }

    fun applyTo(request: ObjectNode) {
        verifyThinking(request)
        request.remove(if (field == "max_tokens") "max_completion_tokens" else "max_tokens")
        request.put(field, tokens)
    }
}

internal fun thinkingBudget(thinking: JsonNode, limit: Long): JsonNode? {
    val budget = thinking.get("budget_tokens")
    if (budget != null && (!budget.isIntegralNumber || !budget.canConvertToLong() || budget.longValue() !in 1 until limit))
        rejectPrepaid("thinking.budget_tokens must be less than the authorized max_tokens")
    return budget
}

/** Provider and supplier profile may select different contracts. The higher priority governs the outbound wire. */
internal interface PrepaidChatPolicy {
    val priority: Int get() = 0
    fun matches(endpoint: UpstreamEndpoint, profile: String?): Boolean = false
    fun supportsNativeClientHints(endpoint: UpstreamEndpoint): Boolean = false
    fun supportsMeteredSearch(endpoint: UpstreamEndpoint): Boolean = false
    fun alwaysLimitChat(endpoint: UpstreamEndpoint): Boolean = false
    val limitStructuredChat: Boolean get() = false
    val acceptsEnableThinking: Boolean get() = false
    val acceptsChatThinking: Boolean get() = false

    fun chatLimit(endpoint: UpstreamEndpoint, body: ObjectNode, limit: Long): PrepaidChatLimit {
        val compat = endpoint.compat
        if (compat != null && ("max_completion_tokens -> max_tokens" in compat.rewriteRules().orEmpty() ||
                "max_completion_tokens" in compat.stripFields().orEmpty()))
            rejectPrepaid("This endpoint strips or rewrites max_completion_tokens; prepaid reasoning requires a verified total output limit")
        return PrepaidChatLimit("max_completion_tokens", limit)
    }

    fun checkMessagesThinking(endpoint: UpstreamEndpoint, thinking: JsonNode, limit: Long) {
        val mode = thinking.path("type").asString()
        if (mode == "disabled") return
        val budget = thinkingBudget(thinking, limit)
        if (mode == "enabled" && (budget == null || budget.longValue() < 1024))
            rejectPrepaid("Anthropic manual thinking requires budget_tokens of at least 1024 below max_tokens")
    }
}

private object StandardPrepaidChat : PrepaidChatPolicy

internal fun List<PrepaidChatPolicy>.policyFor(endpoint: UpstreamEndpoint, profile: String?): BoundPrepaidChat {
    var selected: PrepaidChatPolicy? = null
    var alwaysLimitChat = false
    val priorities = HashSet<Int>()
    for (policy in this) {
        if (!policy.matches(endpoint, profile)) continue
        require(priorities.add(policy.priority)) { "Duplicate prepaid policy priority ${policy.priority} for endpoint '${endpoint.id}'" }
        // Even a lower-priority contract may require a combined cap for a plain-text request.
        if (policy.alwaysLimitChat(endpoint)) alwaysLimitChat = true
        if (selected == null || policy.priority > selected.priority) selected = policy
    }
    return BoundPrepaidChat(endpoint, selected ?: StandardPrepaidChat, alwaysLimitChat)
}

internal class BoundPrepaidChat(private val endpoint: UpstreamEndpoint, private val policy: PrepaidChatPolicy,
                               private val alwaysLimitChat: Boolean) {
    val supportsNativeClientHints = policy.supportsNativeClientHints(endpoint)
    val supportsMeteredSearch = policy.supportsMeteredSearch(endpoint)

    fun needsThinkingSwitch(body: ObjectNode) = policy.acceptsEnableThinking && !body.path("enable_thinking").asBoolean(true)

    fun prepaidReasoningLimit(body: ObjectNode, api: ChatApi, rewritten: Boolean = false): PrepaidChatLimit? {
        if (api != ChatApi.CHAT_COMPLETIONS && api != ChatApi.MESSAGES) return null
        val thinking = body.get("thinking")?.takeUnless { it.isNull }
        val force = api == ChatApi.CHAT_COMPLETIONS && (alwaysLimitChat || policy.limitStructuredChat && body.hasNonNull("response_format"))
        // The caller was checked before injection. A supplier-specific off switch cannot add thinking.
        val toggle = body.has("enable_thinking") && (!rewritten || policy.acceptsEnableThinking || body.path("enable_thinking").asBoolean(true))
        if (thinking == null && !body.has("reasoning_effort") && !toggle && !force) return null
        val limit = (body.get("max_tokens") ?: body.get("max_completion_tokens"))?.longValue()
            ?: rejectPrepaid("Prepaid thinking requires a verified output token limit")
        if (api == ChatApi.MESSAGES) {
            if (thinking != null) policy.checkMessagesThinking(endpoint, thinking, limit)
            return null
        }
        if (toggle && !policy.acceptsEnableThinking)
            rejectPrepaid("This Chat endpoint does not support prepaid enable_thinking")
        if (thinking != null && (!policy.acceptsChatThinking || thinking.size() != 1 || thinking.path("type").asString() == "adaptive"))
            rejectPrepaid("Prepaid Chat thinking requires a compatible endpoint and type enabled or disabled")
        return policy.chatLimit(endpoint, body, limit)
    }
}
