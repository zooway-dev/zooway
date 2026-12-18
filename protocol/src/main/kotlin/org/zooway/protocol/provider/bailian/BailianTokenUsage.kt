package org.zooway.protocol.provider.bailian

import org.zooway.common.catalog.ChatApi
import org.zooway.protocol.llm.dialect.reconcileChatUsage
import org.zooway.protocol.llm.dialect.reconcileMessagesUsage
import org.zooway.protocol.llm.dialect.reconcileResponsesUsage
import org.zooway.protocol.llm.usage.CacheWrites
import org.zooway.protocol.llm.usage.ChatUsageFormat
import org.zooway.protocol.llm.usage.NativeUsage
import org.zooway.protocol.llm.usage.TokenReconciliation
import org.springframework.stereotype.Component
import tools.jackson.databind.node.ObjectNode

@Component
internal class BailianChatTokenUsage : ChatUsageFormat {
    override val id = "bailian-chat"
    override val overrideApi = ChatApi.CHAT_COMPLETIONS
    override fun reconcile(usage: ObjectNode?) = reconcileChatUsage(usage, BailianTokenUsage)
}

@Component
internal class BailianResponsesTokenUsage : ChatUsageFormat {
    override val id = "bailian-responses"
    override val overrideApi = ChatApi.RESPONSES
    override fun reconcile(usage: ObjectNode?) = reconcileResponsesUsage(usage, BailianTokenUsage)
}

@Component
internal class BailianMessagesTokenUsage : ChatUsageFormat {
    override val id = "bailian-messages"
    override val overrideApi = ChatApi.MESSAGES
    override fun reconcile(usage: ObjectNode?) = reconcileMessagesUsage(usage, BailianTokenUsage)
}

private object BailianTokenUsage : NativeUsage {
    override fun messageHits(tokens: TokenReconciliation, reported: Long?): Long? = with(tokens) {
        bailianAliases("cache_read_input_tokens", reported, "prompt_tokens_details.cached_tokens", detail("prompt_tokens_details", "cached_tokens"))
    }
    override fun cacheWrites(tokens: TokenReconciliation, group: String, fields: ObjectNode?) = tokens.bailianWrites(group, fields)
    override fun recordCacheTtl(tokens: TokenReconciliation, result: ObjectNode, writes: CacheWrites, ttl: String?, messages: Boolean) {
        result.put("cacheWrite1hTokens", writes.oneHour)
    }
}

private fun TokenReconciliation.bailianAliases(a: String, first: Long?, b: String, second: Long?): Long? {
    if (first != null && second != null && first != second) {
        issues.add("$a disagrees with $b")
        return null
    }
    return first ?: second
}

/** Older explicit-cache replies and Qwen4 report the same writes with different names. Both can occur in one reply. */
private fun TokenReconciliation.bailianWrites(group: String, fields: ObjectNode?): CacheWrites {
    val prefix = if (group.isEmpty()) "" else "$group."
    val before = issues.size()
    val writeName = "${prefix}cache_write_tokens"
    val creationName = "${prefix}cache_creation_input_tokens"
    val total = bailianAliases(writeName, counter(writeName, fields?.get("cache_write_tokens")),
        creationName, counter(creationName, fields?.get("cache_creation_input_tokens")))
    val creation = details("${prefix}cache_creation", fields?.get("cache_creation"))
    val response = details("${prefix}cache_write_tokens_details", fields?.get("cache_write_tokens_details"))
    fun ttl(duration: String): Long? {
        val classic = "ephemeral_${duration}_input_tokens"
        val modern = "ttl_${duration}_tokens"
        return bailianAliases(classic, counter("${prefix}cache_creation.$classic", creation?.get(classic)),
            modern, counter("${prefix}cache_write_tokens_details.$modern", response?.get(modern)))
    }
    val short = ttl("5m")
    val long = ttl("1h")
    val sum = (short ?: 0L).toBigInteger() + (long ?: 0L).toBigInteger()
    if (sum > (total ?: Long.MAX_VALUE).toBigInteger() ||
        (short != null && long != null && total != null && sum != total.toBigInteger())) {
        issues.add("Cache TTL counts disagree with the cache write total")
        return CacheWrites(total, null)
    }
    if (issues.size() != before) return CacheWrites(total, long)
    val writes = total ?: if (short != null && long != null) sum.toLong().also { derived.add("cacheWriteTokens") } else null
    val oneHour = long ?: when {
        writes == 0L -> 0L
        writes != null && short != null -> writes - short
        else -> null
    }?.also { derived.add("cacheWrite1hTokens") }
    return CacheWrites(writes, oneHour)
}
