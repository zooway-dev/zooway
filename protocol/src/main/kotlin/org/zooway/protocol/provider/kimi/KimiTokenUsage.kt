package org.zooway.protocol.provider.kimi

import org.zooway.common.catalog.ChatApi
import org.zooway.protocol.llm.dialect.reconcileChatUsage
import org.zooway.protocol.llm.dialect.reconcileMessagesUsage
import org.zooway.protocol.llm.dialect.reconcileResponsesUsage
import org.zooway.protocol.llm.usage.CacheWrites
import org.zooway.protocol.llm.usage.ChatUsageFormat
import org.zooway.protocol.llm.usage.NativeUsage
import org.zooway.protocol.llm.usage.TokenReconciliation
import org.springframework.stereotype.Component
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

// Batch output may arrive without the original request. Only request-aware reconciliation applies the default TTL.
internal abstract class KimiTokenUsage(final override val id: String, private val cacheOptions: String) : ChatUsageFormat {
    abstract fun normalize(usage: ObjectNode?, cacheTtl: String?): ObjectNode
    final override fun reconcile(usage: ObjectNode?) = normalize(usage, null)

    final override fun forRequest(request: ObjectNode): (ObjectNode?) -> ObjectNode {
        val ttl = request.path(cacheOptions).path("ttl").asString("5m")
        return { usage -> normalize(usage, ttl) }
    }
}

@Component
internal class KimiChatTokenUsage : KimiTokenUsage("kimi-chat", "prompt_cache_options") {
    override val overrideApi = ChatApi.CHAT_COMPLETIONS
    override fun normalize(usage: ObjectNode?, cacheTtl: String?) = reconcileKimiChatTokens(usage, cacheTtl)
}

fun reconcileKimiChatTokens(usage: ObjectNode?, cacheWriteTtl: String? = null): ObjectNode {
    val details = usage?.get("prompt_tokens_details")
    // Moonshot's final Chat usage can report writes and omit both read aliases when no cached tokens were read.
    if (usage != null && details is ObjectNode && details.hasNonNull("cache_write_tokens") &&
        !usage.has("cached_tokens") && !details.has("cached_tokens")) {
        val withZeroRead = JsonNodeFactory.instance.objectNode().setAll(usage).put("cached_tokens", 0L)
        val counts = reconcileChatUsage(withZeroRead, KimiUsage, cacheWriteTtl)
        if (counts.path("status").asString() == "consistent") {
            counts.withArrayProperty("derived").add("cacheHitTokens")
            return counts
        }
    }
    return reconcileChatUsage(usage, KimiUsage, cacheWriteTtl)
}

@Component
internal class KimiResponsesTokenUsage : KimiTokenUsage("kimi-responses", "prompt_cache_options") {
    override val overrideApi = ChatApi.RESPONSES
    override fun normalize(usage: ObjectNode?, cacheTtl: String?) =
        reconcileResponsesUsage(usage, KimiUsage, cacheTtl)
}

@Component
internal class KimiMessagesTokenUsage : KimiTokenUsage("kimi-messages", "cache_control") {
    override val overrideApi = ChatApi.MESSAGES
    override fun normalize(usage: ObjectNode?, cacheTtl: String?) = reconcileMessagesUsage(usage, KimiUsage, cacheTtl)
}

private object KimiUsage : NativeUsage {
    override fun checkMessageOutput(tokens: TokenReconciliation, output: Long?) {
        val thinking = tokens.detail("output_tokens_details", "thinking_tokens")
        if (output != null && thinking != null && thinking > output) tokens.issues.add("thinking_tokens exceeds output_tokens")
    }
    override fun recordCacheTtl(tokens: TokenReconciliation, result: ObjectNode, writes: CacheWrites, ttl: String?, messages: Boolean) {
        result.put("cacheWrite1hTokens", tokens.kimiOneHourWrites(writes.total, ttl, messages))
    }
}

private fun TokenReconciliation.kimiOneHourWrites(write: Long?, ttl: String?, nativeBreakdown: Boolean = false): Long? {
    val breakdown = if (nativeBreakdown) details("cache_creation") else null
    val short = counter("cache_creation.ephemeral_5m_input_tokens", breakdown?.get("ephemeral_5m_input_tokens"))
    val long = counter("cache_creation.ephemeral_1h_input_tokens", breakdown?.get("ephemeral_1h_input_tokens"))
    val combined = (short ?: 0L).toBigInteger() + (long ?: 0L).toBigInteger()
    if (combined > (write ?: Long.MAX_VALUE).toBigInteger() ||
        (write != null && short != null && long != null && combined != write.toBigInteger())) {
        issues.add("cache_creation TTL counts disagree with cache_creation_input_tokens")
        return null
    }
    if (long != null || write == null || !issues.isEmpty) return long
    val value = when {
        short != null -> write - short
        write == 0L || ttl == "5m" -> 0L
        ttl == "1h" -> write
        else -> return null
    }
    derived.add("cacheWrite1hTokens")
    return value
}
