package org.zooway.protocol.provider.deepseek

import org.zooway.common.catalog.ChatApi
import org.zooway.protocol.llm.usage.ChatUsageFormat
import org.zooway.protocol.llm.usage.TokenReconciliation
import org.springframework.stereotype.Component
import tools.jackson.databind.node.ObjectNode

@Component
class DeepSeekTokenUsage : ChatUsageFormat {
    override val id = "deepseek"
    override val overrideApi = ChatApi.CHAT_COMPLETIONS
    override fun reconcile(usage: ObjectNode?) = reconcileDeepSeekTokens(usage)
}

fun reconcileDeepSeekTokens(usage: ObjectNode?): ObjectNode = with(TokenReconciliation(usage)) {
    val input = counter("prompt_tokens")
    val directHit = counter("prompt_cache_hit_tokens")
    val detailHit = detail("prompt_tokens_details", "cached_tokens")
    var hit = directHit ?: detailHit
    if (directHit != null && detailHit != null && directHit != detailHit) {
        issues.add("prompt_cache_hit_tokens disagrees with prompt_tokens_details.cached_tokens")
        hit = null
    }
    var miss = counter("prompt_cache_miss_tokens")

    // Unknown counts contribute zero only to the minimum possible sum.
    val cacheMinimum = (hit ?: 0L).toBigInteger() + (miss ?: 0L).toBigInteger()
    if (cacheMinimum > (input ?: Long.MAX_VALUE).toBigInteger() ||
        (input != null && hit != null && miss != null && cacheMinimum != input.toBigInteger())) {
        issues.add("cache hit and miss counts cannot reconcile with prompt_tokens")
    }
    var canDeriveCache = issues.isEmpty

    val output = counter("completion_tokens")
    val total = counter("total_tokens")
    val reasoning = detail("completion_tokens_details", "reasoning_tokens")
    if (output != null && reasoning != null && reasoning > output) {
        issues.add("reasoning_tokens exceeds completion_tokens")
    }
    val inputFloor = input?.toBigInteger() ?: cacheMinimum
    val totalFloor = inputFloor + maxOf(output ?: 0L, reasoning ?: 0L).toBigInteger()
    val inputIsKnown = input != null || (hit != null && miss != null)
    if (totalFloor > (total ?: Long.MAX_VALUE).toBigInteger() ||
        (total != null && inputIsKnown && output != null && inputFloor + output.toBigInteger() != total.toBigInteger())) {
        issues.add("input and output counts cannot reconcile with total_tokens")
        canDeriveCache = false
    }

    if (canDeriveCache && input != null) {
        if (hit == null && miss != null) {
            hit = input - miss
            derived.add("cacheHitTokens")
        } else if (hit != null && miss == null) {
            miss = input - hit
            derived.add("cacheMissTokens")
        }
    }
    finish(input, hit, miss, output, total)
}
