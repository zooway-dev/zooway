package org.zooway.protocol.llm

import org.zooway.common.billing.ChatRejection
import org.zooway.common.catalog.RuntimeCatalog.ForbiddenRule
import org.zooway.common.observability.AttemptRef
import org.zooway.common.routing.ChannelRouting.Cause
import org.zooway.protocol.catalog.UpstreamAuth
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.llm.dialect.reconcileChatUsage
import org.zooway.protocol.llm.transport.chatRejection
import org.zooway.protocol.llm.transport.classifyProviderRefusal
import org.zooway.protocol.llm.usage.ChatUsageLog
import org.zooway.protocol.llm.usage.ProviderInspection
import org.zooway.protocol.transport.OutboundHeaders
import org.zooway.protocol.transport.UpstreamProxy
import java.net.URI
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

class ProviderRefusalTest {
    @Test fun onlyConfirmedPreExecutionRefusals() {
        val mapper = JsonMapper.shared()
        fun rejection(status: Int, code: String): ChatRejection? {
            val body = mapper.createObjectNode()
            body.putObject("error").put("code", code).put("type", "invalid_request_error")
            return chatRejection(status, body, classifyProviderRefusal(status, body))
        }
        assertEquals(ChatRejection.INVALID_PARAMETER, rejection(400, "invalid_parameter_error"))
        assertEquals(ChatRejection.VALIDATION, rejection(422, "validation_error"))
        assertEquals(ChatRejection.AUTHENTICATION, rejection(401, "invalid_api_key"))
        assertEquals(ChatRejection.PERMISSION, rejection(403, "permission_denied"))
        assertEquals(ChatRejection.RATE_LIMIT, rejection(429, "rate_limit_exceeded"))
        assertNull(rejection(400, "unknown"))
        assertNull(rejection(400, "content_filter"))
        assertNull(rejection(403, "unknown"))
        assertNull(rejection(503, "invalid_parameter_error"))
        val reply = mapper.createObjectNode()
        reply.putObject("error").put("code", "invalid_parameter_error")
        reply.putObject("usage").put("prompt_tokens", 12)
        assertNull(chatRejection(400, reply, Cause.CLIENT))
        reply.remove("usage")
        reply.putArray("choices").addObject()
        assertNull(chatRejection(400, reply, Cause.CLIENT))
    }

    @Test fun usageAndUnfinishedReadsOverrideRejection() {
        val endpoint = UpstreamEndpoint("endpoint", "provider", "model", null, URI("https://example.invalid"),
            "TEST_API_KEY", OutboundHeaders.compile("endpoint", emptyMap(), emptyMap()), UpstreamProxy(), UpstreamAuth.BEARER, null)
        fun meter(reason: String, usage: ObjectNode? = null): ObjectNode {
            val inspection = ProviderInspection(false)
            val record = ChatUsageLog(AttemptRef("request", "attempt"), false, endpoint, "model", "chat/completions",
                { reconcileChatUsage(it) }, billable = false, inspection = inspection)
            record.observeHttp(400, null)
            record.observe(null, usage)
            record.refusal(Cause.CLIENT, ChatRejection.INVALID_PARAMETER)
            record.writeFinalUsage(reason)
            return requireNotNull(inspection.finished)["reconciliation"] as ObjectNode
        }
        assertEquals("INVALID_PARAMETER", meter("http_error").path("rejection").asString())
        assertNull(meter("deadline").get("rejection"))
        val usage = JsonMapper.shared().createObjectNode().put("prompt_tokens", 12)
        assertNull(meter("http_error", usage).get("rejection"))
    }

    @Test fun `flat or missing messages retain the provider status classification`() {
        val body = JsonMapper.builder().build().createObjectNode().put("message", "provider rejected request")
        assertEquals(Cause.RATE_LIMIT, classifyProviderRefusal(429, body))
        body.put("message", "content blocked by policy")
        assertEquals(Cause.CONTENT, classifyProviderRefusal(403, body))
        body.putObject("error").putObject("message")
        assertEquals(Cause.CONTENT, classifyProviderRefusal(403, body))
        body.remove("message")
        assertEquals(Cause.SERVER, classifyProviderRefusal(503, body))
    }

    @Test fun `configured 403 matches only the provider error fields and falls back to native classification`() {
        val mapper = JsonMapper.builder().build()
        val rules = listOf(ForbiddenRule(Cause.CONTENT, "relay", "policy:"), ForbiddenRule(Cause.BILLING, "relay", "quota:"))
        fun classify(status: Int, code: String, message: String): Cause {
            val body = mapper.createObjectNode().apply {
                putObject("error").put("code", code).put("message", message)
                put("prompt", "quota:")
            }
            return classifyProviderRefusal(status, body, rules)
        }
        assertEquals(Cause.BILLING, classify(403,"RELAY","Quota: refill"))
        assertEquals(Cause.CONTENT, classify(403,"RELAY","Policy: rejected"))
        assertEquals(Cause.UNKNOWN_FORBIDDEN, classify(403,"relay","user said quota:"))
        assertEquals(Cause.PERMISSION, classify(403,"permission_denied",""))
        assertEquals(Cause.CLIENT, classify(400,"relay","quota:"))
    }
}
