package org.zooway.protocol.provider.bedrock

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.JsonNodeFactory

class BedrockUsageTest {
    private val format = BedrockTokenUsage()
    private val ordinary = JsonNodeFactory.instance.objectNode().put("inputTokens", 10).put("outputTokens", 3)

    @Test
    fun optionalCacheCountersAreZeroOnlyWhenTheReportedTotalProvesIt() {
        val plain = format.reconcile(ordinary.put("totalTokens", 13))
        assertEquals("consistent", plain.path("status").asString())
        assertEquals(0, plain.path("cacheHitTokens").asInt(-1))
        val incomplete = format.reconcile(ordinary.put("totalTokens", 20))
        assertEquals("incomplete", incomplete.path("status").asString())
        assertTrue(incomplete.path("cacheHitTokens").isNull)
        assertTrue(incomplete.path("cacheWriteTokens").isNull)
    }

    @Test
    fun conflictingCacheWriteTtlsKeepTheUsageUnderReview() {
        ordinary.put("totalTokens", 28).put("cacheReadInputTokens", 10).put("cacheWriteInputTokens", 5)
            .putArray("cacheDetails").addObject().put("ttl", "1h").put("inputTokens", 6)
        assertEquals("inconsistent", format.reconcile(ordinary).path("status").asString())
    }
}
