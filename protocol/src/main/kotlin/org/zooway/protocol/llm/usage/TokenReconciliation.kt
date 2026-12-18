package org.zooway.protocol.llm.usage

import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

internal class TokenReconciliation(private val usage: ObjectNode?) {
    private val result = JsonNodeFactory.instance.objectNode()
    val issues = result.putArray("issues")
    val derived = result.putArray("derived")
    private var sawCounter = false

    fun counter(name: String, node: JsonNode? = usage?.get(name)): Long? {
        if (node == null || node.isNull) return null
        if (!node.isIntegralNumber || node.bigIntegerValue().signum() < 0) {
            issues.add("$name must be a nonnegative 64-bit integer")
            return null
        }
        if (!node.canConvertToLong()) {
            issues.add("$name exceeds the signed 64-bit token limit")
            return null
        }
        sawCounter = true
        return node.longValue()
    }

    fun details(group: String, node: JsonNode? = usage?.get(group)): ObjectNode? {
        if (node == null || node.isNull) return null
        if (node is ObjectNode) return node
        issues.add("$group must be an object")
        return null
    }

    fun detail(group: String, name: String): Long? = counter("$group.$name", details(group)?.get(name))

    fun cacheFields(writes: Long?): ObjectNode = result.put("cacheWriteTokens", writes)

    fun finish(input: Long?, hit: Long?, miss: Long?, output: Long?, total: Long?): ObjectNode {
        result.put("inputTokens", input)
        result.put("cacheHitTokens", hit)
        result.put("cacheMissTokens", miss)
        result.put("outputTokens", output)
        result.put("totalTokens", total)
        val status = when {
            !issues.isEmpty -> "inconsistent"
            input != null && hit != null && miss != null && output != null && total != null -> "consistent"
            sawCounter -> "incomplete"
            else -> "unknown"
        }
        return result.put("status", status)
    }
}
