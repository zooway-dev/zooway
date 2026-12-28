package org.zooway.protocol.transport

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.zooway.common.catalog.RewriteRules.Header
import org.zooway.common.catalog.rewrite.HeaderRewrites
import org.zooway.common.catalog.rewrite.RewriteValues
import org.zooway.common.observability.AttemptRef
import java.time.Instant

class OutboundRewriteTest {
    @Test fun runtimeChecksBothLocalAndCatalogHeadersAndSharesTheAttemptClock() {
        val configured = OutboundHeaders.compile("test", mapOf("X-Workspace" to "demo"), emptyMap())
            .overlay(OutboundHeaders.compile("test", emptyMap(), mapOf("X-Existing" to "unix-millis")))
        fun plan(header: String) = HeaderRewrites.compile(listOf(Header(header, null, null, null, "unix-millis")),
            emptyList(), emptySet(), null, configured.configuredNames())
        for (collision in listOf("x-EXISTING", "X-Workspace"))
            assertThrows(IllegalArgumentException::class.java) { plan(collision) }
        val values = RewriteValues(AttemptRef("public", "a"), "model", Instant.ofEpochMilli(1_700_000_123_456))
        val outgoing = HttpHeaders()
        configured.writeTo(outgoing, values.now)
        checkNotNull(plan("X-New")).writeRequest(HttpHeaders.EMPTY, outgoing, values)
        assertEquals("1700000123456", outgoing.getFirst("X-Existing"))
        assertEquals("1700000123456", outgoing.getFirst("X-New"))
        assertEquals("demo", outgoing.getFirst("X-Workspace"))
        OutboundHeaders.compile("legacy", mapOf("X-Internal-Tenant" to "unchanged"), emptyMap())
        for (slot in listOf("X-Gateway-Rewrite-In-0", "x-gateway-rewrite-revision"))
            assertThrows(IllegalArgumentException::class.java) { OutboundHeaders.compile("test", mapOf(slot to "value"), emptyMap()) }
    }

    @Test fun userAgentPassThroughCanReplaceOnlyTheSiteFallback() {
        val rules = listOf(Header("User-Agent", "user-agent", null, null, null))
        fun headers(config: OutboundHeaders) =
            checkNotNull(HeaderRewrites.compile(rules, emptyList(), emptySet(), null, config.configuredNames()))

        val site = OutboundHeaders.defaults("test", mapOf("User-Agent" to "site"))
            .overlay(OutboundHeaders.compile("test", mapOf("X-Other" to "keep"), emptyMap()))
            .blocking(emptySet())
        val plan = headers(site)
        val values = RewriteValues(AttemptRef("public", "a"), "model")
        for (agent in listOf(null, "sdk")) {
            val client = HttpHeaders().apply { if (agent != null) set("user-agent", agent) }
            val hop = HttpHeaders().apply { plan.delegateRequest(client, this) }
            val outgoing = HttpHeaders().apply { site.writeTo(this, values.now) }
            plan.writeRequest(hop, outgoing, values)
            assertEquals(listOf(agent ?: "site"), outgoing["User-Agent"])
            assertEquals("keep", outgoing.getFirst("X-Other"))
        }
        val explicit = OutboundHeaders.compile("provider", mapOf("user-agent" to "site"), emptyMap())
        val generated = OutboundHeaders.compile("endpoint", emptyMap(), mapOf("USER-AGENT" to "unix-seconds"))
        assertThrows(IllegalArgumentException::class.java) { headers(site.overlay(explicit)) }
        assertThrows(IllegalArgumentException::class.java) { headers(site.overlay(generated)) }
    }
}
