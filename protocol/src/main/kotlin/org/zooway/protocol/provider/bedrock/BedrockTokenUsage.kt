package org.zooway.protocol.provider.bedrock

import org.zooway.protocol.llm.usage.ChatUsageFormat
import org.zooway.protocol.llm.usage.TokenReconciliation
import org.springframework.stereotype.Component
import tools.jackson.databind.node.ObjectNode

@Component
internal class BedrockTokenUsage : ChatUsageFormat {
    override val id = BEDROCK_CONVERSE

    override fun reconcile(usage: ObjectNode?): ObjectNode = with(TokenReconciliation(usage)) {
        val ordinary = counter("inputTokens")
        val out = counter("outputTokens")
        val total = counter("totalTokens")
        var hit = counter("cacheReadInputTokens")
        var write = counter("cacheWriteInputTokens")
        // AWS cache counters are optional. A reported total can prove that the absent bucket(s) contain zero.
        if (total != null && sum(sum(ordinary, out), sum(hit ?: 0, write ?: 0)) == total) {
            if (usage?.has("cacheReadInputTokens") == false && hit == null) hit = 0
            if (usage?.has("cacheWriteInputTokens") == false && write == null) write = 0
        }
        val miss = sum(ordinary, write)
        val input = sum(miss, hit)
        val expected = sum(input, out)
        if (total != null && expected != null && expected != total) issues.add("totalTokens disagrees with input, cache and output")
        val result = cacheFields(write)
        val details = usage?.get("cacheDetails")
        if (details != null) {
            val groups = mutableMapOf<String, Long?>()
            if (!details.isArray) issues.add("cacheDetails must be an array")
            else for (detail in details) {
                val ttl = detail.path("ttl").asString("")
                if (ttl !in setOf("5m", "1h") || ttl in groups) issues.add("Invalid or duplicate cache TTL")
                groups[ttl] = counter("cacheDetails.inputTokens", detail.get("inputTokens"))
            }
            val counted = sum(groups.getOrDefault("5m", 0), groups.getOrDefault("1h", 0))
            if (write != null && counted != null && write != counted) issues.add("cacheDetails disagrees with cacheWriteInputTokens")
            result.put("cacheWrite1hTokens", groups.getOrDefault("1h", 0))
        } else if (write == 0L) result.put("cacheWrite1hTokens", 0)
        finish(input, hit, miss, out, total)
    }

    private fun TokenReconciliation.sum(a: Long?, b: Long?): Long? {
        if (a == null || b == null) return null
        if (Long.MAX_VALUE - a >= b) return a + b
        issues.add("Token sum exceeds the signed 64-bit limit")
        return null
    }
}
