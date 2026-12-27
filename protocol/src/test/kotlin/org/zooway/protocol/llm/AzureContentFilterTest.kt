package org.zooway.protocol.llm

import org.zooway.common.catalog.RuntimeCatalog.ForbiddenRule
import org.zooway.common.routing.ChannelRouting.Cause
import org.zooway.protocol.llm.transport.chatRejection
import org.zooway.protocol.llm.transport.classifyProviderRefusal
import org.zooway.protocol.llm.transport.filteredOutput
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

class AzureContentFilterTest {
    private val mapper = JsonMapper.builder().build()

    @Test fun structuredContentRefusalPrecedesRoutingAndCanNeverInferZeroPurchase() {
        val custom = listOf(ForbiddenRule(Cause.PERMISSION, "relay", null))
        for (field in listOf("innererror", "innerError")) {
            val body = mapper.createObjectNode()
            body.putObject("error").put("code", "relay").putObject(field).put("code", "ResponsibleAIPolicyViolation")
            for (status in listOf(400, 403, 429, 503)) {
                val cause = classifyProviderRefusal(status, body, custom)
                assertEquals(Cause.CONTENT, cause)
                assertNull(chatRejection(status, body, cause))
            }
        }
        val normal = mapper.createObjectNode().put("input", "content_filter")
        normal.putObject("error").put("code", "relay").put("message", "reply contains ResponsibleAIPolicyViolation")
        assertEquals(Cause.RATE_LIMIT, classifyProviderRefusal(429, normal))
        assertEquals(Cause.PERMISSION, classifyProviderRefusal(403, normal, custom))
    }

    @Test fun annotationsAndLengthAreNotSafetyStops() {
        val frame = mapper.createObjectNode()
        val choice = frame.putArray("choices").addObject()
        choice.putObject("content_filter_results").putObject("hate").put("filtered", false)
        assertFalse(filteredOutput(frame))
        choice.put("finish_reason", "length")
        assertFalse(filteredOutput(frame))
        choice.put("finish_reason", "content_filter")
        assertTrue(filteredOutput(frame))
        val event = mapper.createObjectNode().put("type", "response.incomplete")
        val response = event.putObject("response").put("status", "incomplete")
        val details = response.putObject("incomplete_details").put("reason", "max_output_tokens")
        assertFalse(filteredOutput(event))
        details.put("reason", "content_filter")
        assertTrue(filteredOutput(event))
        assertTrue(filteredOutput(response))
        val error = mapper.createObjectNode().put("type", "error").put("code", "content_filter")
        assertTrue(filteredOutput(error))
    }
}
