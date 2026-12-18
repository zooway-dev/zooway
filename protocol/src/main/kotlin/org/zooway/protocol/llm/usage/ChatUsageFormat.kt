package org.zooway.protocol.llm.usage

import org.zooway.common.catalog.ChatApi
import java.math.BigInteger
import tools.jackson.databind.node.ObjectNode

interface ChatUsageFormat {
    val id: String
    /** Only explicitly compatible formats may override the configured adapter for a public API. */
    val overrideApi: ChatApi? get() = null

    fun reconcile(usage: ObjectNode?): ObjectNode

    fun forRequest(request: ObjectNode): (ObjectNode?) -> ObjectNode = ::reconcile
}

internal data class CacheWrites(val total: Long?, val oneHour: Long? = null)

/** Fields shared by the OpenAI and Anthropic wire formats. A provider can refine the counters it reports. */
internal interface NativeUsage {
    fun messageHits(tokens: TokenReconciliation, reported: Long?) = reported
    fun cacheWrites(tokens: TokenReconciliation, group: String, fields: ObjectNode?): CacheWrites {
        val count = if (group.isEmpty()) tokens.counter("cache_creation_input_tokens")
            else tokens.counter("$group.cache_write_tokens", fields?.get("cache_write_tokens"))
        return CacheWrites(count)
    }
    fun checkMessageOutput(tokens: TokenReconciliation, output: Long?) {}
    fun recordCacheTtl(tokens: TokenReconciliation, result: ObjectNode, writes: CacheWrites, ttl: String?, messages: Boolean) {}
    companion object Standard : NativeUsage
}

internal val MAX_TOKEN_COUNT: BigInteger = Long.MAX_VALUE.toBigInteger()
internal fun knownTokenSum(vararg terms: Long?): BigInteger =
    terms.fold(BigInteger.ZERO) { sum, value -> if (value == null) sum else sum + value.toBigInteger() }
