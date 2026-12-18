package org.zooway.protocol.llm.dialect

import org.zooway.common.catalog.ChatApi
import org.zooway.protocol.llm.usage.ChatUsageFormat
import org.zooway.protocol.llm.usage.MAX_TOKEN_COUNT
import org.zooway.protocol.llm.usage.NativeUsage
import org.zooway.protocol.llm.usage.TokenReconciliation
import org.zooway.protocol.llm.usage.knownTokenSum
import org.springframework.stereotype.Component
import tools.jackson.databind.node.ObjectNode

@Component
class AnthropicMessagesTokenUsage : ChatUsageFormat {
    override val id = "anthropic-messages"
    override val overrideApi = ChatApi.MESSAGES
    override fun reconcile(usage: ObjectNode?) = reconcileMessagesUsage(usage)
}

internal fun reconcileMessagesUsage(usage: ObjectNode?, dialect: NativeUsage = NativeUsage.Standard, cacheTtl: String? = null): ObjectNode =
    with(TokenReconciliation(usage)) {
        val ordinary = counter("input_tokens")
        val read = counter("cache_read_input_tokens")
        val hit = dialect.messageHits(this, read)
        val writes = dialect.cacheWrites(this, "", usage)
        val write = writes.total
        val output = counter("output_tokens")
        dialect.checkMessageOutput(this, output)

        // Check even incomplete observations: the known nonnegative terms give a lower bound.
        fun sum(name: String, vararg terms: Long?): Long? {
            val minimum = knownTokenSum(*terms)
            if (minimum > MAX_TOKEN_COUNT) {
                issues.add("$name exceeds the signed 64-bit token limit")
                return null
            }
            if (terms.any { it == null }) return null
            derived.add(name)
            return minimum.toLong()
        }

        val input = sum("inputTokens", ordinary, hit, write)
        val miss = sum("cacheMissTokens", ordinary, write)
        val total = sum("totalTokens", ordinary, hit, write, output)
        dialect.recordCacheTtl(this, cacheFields(write), writes, cacheTtl, messages = true)
        finish(input, hit, miss, output, total)
    }
