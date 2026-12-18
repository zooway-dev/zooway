package org.zooway.protocol.llm.dialect

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

internal class GeminiUsageTest {
    private val mapper = JsonMapper.shared()
    private val format = GeminiUsage()

    @Test
    fun missingCacheAndContradictoryTotalsRemainReviewable() {
        fun counts(data: String) = format.reconcile(mapper.readTree(data) as ObjectNode)
        val absent = counts("""{"promptTokenCount":3,"candidatesTokenCount":1,"totalTokenCount":4}""")
        assertEquals("incomplete", absent.path("status").asString())
        assertTrue(absent.path("cacheHitTokens").isNull)
        val mismatch = counts("""{"promptTokenCount":4,"cachedContentTokenCount":1,"candidatesTokenCount":2,"thoughtsTokenCount":1,"totalTokenCount":6}""")
        assertEquals("inconsistent", mismatch.path("status").asString())
        val zero = counts("""{"promptTokenCount":4,"cachedContentTokenCount":0,"candidatesTokenCount":2,"thoughtsTokenCount":1,"totalTokenCount":7}""")
        assertEquals("consistent", zero.path("status").asString())
        assertEquals(4, zero.path("cacheMissTokens").asInt())
        assertEquals(3, zero.path("outputTokens").asInt())
    }
}
