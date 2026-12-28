package org.zooway.common.catalog.rewrite

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.zooway.common.access.ModelKeyFormat
import org.zooway.common.catalog.RewriteRules.Header
import org.zooway.common.observability.AttemptRef
import java.time.Instant

class HeaderRewritesTest {
    private val values = RewriteValues(AttemptRef("public", "attempt-a"), "model", Instant.ofEpochMilli(1234567890000))
    private fun forward(from: String, to: String = "X-Target") = Header(to, from, null, null, null)
    private fun pass(name: String) = Header(name, null, null, null, null)
    private fun fixed(name: String, value: String) = Header(name, null, value, null, null)
    private fun compile(request: List<Header> = emptyList(), response: List<Header> = emptyList()) =
        HeaderRewrites.compile(request, response, setOf("X-Site-Deny"), "X-Vendor-Pass", setOf("X-Fixed", "X-Clock"))

    @Test fun reservedAliasesAndCollisionsCannotBeRenamedOrOverwritten() {
        assertNull(compile())
        val reserved = listOf("Authorization", "X-Api-Key", "APIKEY", "Api-Key", "X-Goog-Api-Key", "COOKIE", "set-cookie",
            "Host", "Content-Length", "content-type", "Transfer-Encoding", "Connection", "Trailer", "Expect", "proxy-authorization",
            "X-Forwarded-For", "X-Business-ID", "X-Gateway-Billing-Key", "x-internal-billing-mode", "X-Gateway-Rewrite-In-0",
            "X-Attempt-Id", "X-Site-Deny", "X-Fixed", "x-clock", "x-vendor-pass", "anthropic-beta", "X-Amz-Date",
            "Location", "Access-Control-Allow-Origin", "Cache-Control", "X-Partner-Secret", "*", "X-RateLimit-*",
            "X_Auth", "X-Header\n", "x".repeat(129))
        for (name in reserved) {
            assertThrows(IllegalArgumentException::class.java, { compile(listOf(forward(name))) }, name)
            assertThrows(IllegalArgumentException::class.java, { compile(response = listOf(forward(name))) }, name)
            assertThrows(IllegalArgumentException::class.java, { compile(listOf(fixed(name, "x"))) }, name)
            assertThrows(IllegalArgumentException::class.java, { compile(response = listOf(fixed(name, "x"))) }, name)
        }
        for (id in listOf("x-request-id", "Request-ID", "x-ds-trace-id")) {
            assertThrows(IllegalArgumentException::class.java) { compile(listOf(forward(id))) }
            assertThrows(IllegalArgumentException::class.java) { compile(response = listOf(forward(id, id))) }
        }
    }

    @Test fun onlyExactSingleClientValuesCrossBothHops() {
        val plan = checkNotNull(compile(listOf(forward("X-Client-Trace", "X-Partner-Trace"), forward("X-Hop"),
            Header("X-Clock-Value", null, null, null, "unix-millis"),
            Header("X-Id", null, null, "id_\${attempt_id}", null))))
        val client = HttpHeaders().apply {
            set("x-client-TRACE", "trace")
            set("X-Client-Trace-Extra", "extra")
            set("X-Gateway-Rewrite-In-0", "forged")
            set("X-Hop", "hop")
            add("Connection", "keep-alive")
            add("Connection", "custom, X-hOp")
        }
        val hop = HttpHeaders().apply { plan.delegateRequest(client, this) }
        assertEquals(1, hop.size())
        val outbound = HttpHeaders().apply { plan.writeRequest(hop, this, values) }
        assertEquals(setOf("X-Partner-Trace", "X-Clock-Value", "X-Id"), outbound.headerNames())
        assertEquals("trace", outbound.getFirst("X-Partner-Trace"))
        assertEquals("1234567890000", outbound.getFirst("X-Clock-Value"))
        assertEquals("id_attempt-a", outbound.getFirst("X-Id"))
        client.add("X-Client-Trace", "duplicate")
        assertThrows(IllegalArgumentException::class.java) { plan.delegateRequest(client, HttpHeaders()) }
        hop.set(hop.headerNames().single(), "x\r\ny")
        assertThrows(IllegalArgumentException::class.java) { plan.writeRequest(hop, HttpHeaders(), values) }
        assertThrows(IllegalArgumentException::class.java) { plan.writeRequest(HttpHeaders(), outbound, values) }
    }

    @Test fun preservePublicRequestIdAndSkipInvalidOrHopOnlyUpstreamValues() {
        val plan = checkNotNull(compile(response = listOf(forward("X-Request-ID", "X-Upstream-Request-Id"),
            forward("X-Quota", "X-Remaining"), forward("X-Proxy-Id", "X-Provider"), forward("X-Bad"), fixed("X-Plan", "a"))))
        val provider = HttpHeaders().apply {
            set("X-Request-ID", "supplier")
            add("X-Quota", "1")
            add("X-Quota", "2")
            set("Connection", "x-proxy-id")
            set("X-Proxy-Id", "hop")
            set("X-Bad", "bad\nvalue")
        }
        val hop = HttpHeaders().apply {
            set("X-Request-Id", "public")
            plan.writeResponse(provider, this, values)
        }
        val failed = HttpHeaders.copyOf(hop)
        plan.deliverResponse(failed, false)
        assertEquals(setOf("X-Request-Id"), failed.headerNames())
        plan.deliverResponse(hop, true)
        assertEquals(setOf("X-Request-Id", "X-Upstream-Request-Id", "X-Plan"), hop.headerNames())
        assertEquals("public", hop.getFirst("X-Request-Id"))
        assertEquals("supplier", hop.getFirst("X-Upstream-Request-Id"))
        assertEquals("a", hop.getFirst("X-Plan"))
    }

    @Test fun rejectAmbiguityPrivateAttemptAndUnboundedHeaderGrowth() {
        for (value in listOf("", "bad\t", "\n", "\r", "\u0000", "x".repeat(2049), "\${ENV_NAME}")) {
            assertThrows(IllegalArgumentException::class.java) { compile(listOf(fixed("X-Thing", value))) }
        }
        assertThrows(IllegalArgumentException::class.java) { compile(listOf(forward("X-A"), fixed("x-target", "collision"))) }
        assertThrows(IllegalArgumentException::class.java) { compile(listOf(Header("X-Slot", "X-Input", "also", null, null))) }
        assertThrows(IllegalArgumentException::class.java) { compile(response = listOf(Header("X-Id", null, null, null, "attempt-id"))) }
        assertThrows(IllegalArgumentException::class.java) { compile(response = listOf(Header("X-Id", null, null, "id_\${attempt_id}", null))) }
        assertThrows(IllegalArgumentException::class.java) { compile(List(33) { fixed("X-Slot-$it", "a") }) }
        assertThrows(IllegalArgumentException::class.java) { compile(List(2) { fixed("X-Slot-$it", "a".repeat(2048)) }) }
        val both = List(2) { forward("X-Source", "X-Slot-$it") }
        val plan = checkNotNull(compile(both, both))
        val source = HttpHeaders().apply { set("X-Source", "a".repeat(2048)) }
        assertThrows(IllegalArgumentException::class.java) { plan.delegateRequest(source, HttpHeaders()) }
        val reply = HttpHeaders()
        plan.writeResponse(source, reply, values)
        plan.deliverResponse(reply, true)
        assertEquals(setOf("X-Slot-0"), reply.headerNames())
        assertEquals(2048, reply.getFirst("X-Slot-0")?.length)
    }

    @Test fun prefixAndExactRulesPassOnlyMatchingNamesAndRecheckThePrivateEnvelope() {
        val plan = checkNotNull(compile(listOf(forward("x-stainless-*", "X-Stainless-*"), pass("X-App"), pass("User-Agent"))))
        val client = HttpHeaders().apply {
            set("X-Stainless-Lang", "python")
            set("x-stainless-runtime-version", "1:2")
            set("X-Stainless-Retry", "hop")
            set("Connection", "x-stainless-retry")
            set("X-Stainless-Custom-Secret", "ignored")
            set("X-Stainless-Api-Key", "ignored")
            set("X-Stainless-", "ignored")
            set("X-App", "client")
            set("user-agent", "sdk")
            add("X-StainlessOther", "a".repeat(2049))
            add("X-StainlessOther", "duplicate")
            set("X-Gateway-Rewrite-In-P-0", "X-Stainless-Lang:forged")
        }
        val hop = HttpHeaders().apply { plan.delegateRequest(client, this) }
        assertEquals(4, hop.size())
        val outgoing = HttpHeaders().apply { plan.writeRequest(hop, this, values) }
        assertEquals(4, outgoing.size())
        assertEquals("sdk", outgoing.getFirst("User-Agent"))
        assertEquals("client", outgoing.getFirst("X-App"))
        assertEquals("python", outgoing.getFirst("X-Stainless-Lang"))
        assertEquals("1:2", outgoing.getFirst("X-Stainless-Runtime-Version"))
        val forged = HttpHeaders().apply {
            set("X-Gateway-Rewrite-In-P-0", "Authorization:forged")
            set("X-Gateway-Rewrite-In-P-1", "X-Stainless-Token:forged")
            set("X-Gateway-Rewrite-In-P-2", "X-Stainless-Hidden:forged")
            set("Connection", "X-Stainless-Hidden")
        }
        assertEquals(0, HttpHeaders().apply { plan.writeRequest(forged, this, values) }.size())
        client.add("x-stainless-lang", "duplicate")
        assertThrows(IllegalArgumentException::class.java) { plan.delegateRequest(client, HttpHeaders()) }
    }

    @Test fun responsePrefixesSuppressSensitiveDuplicateHopAndUnmatchedValues() {
        val plan = checkNotNull(compile(response = listOf(pass("x-ratelimit-*"), pass("anthropic-ratelimit-*"))))
        val upstream = HttpHeaders().apply {
            set("X-RateLimit-Remaining-Tokens", "15")
            set("anthropic-ratelimit-requests-reset", "2026-01-01T00:00:00Z")
            set("X-RateLimit-Authorization", "sensitive")
            set("X-RateLimit-Extra", "hidden")
            set("Connection", "x-ratelimit-extra")
            add("X-RateLimit-Limit", "1")
            add("x-ratelimit-limit", "2")
            set("X-RateLimit-Reset", "a".repeat(2049))
            set("Other", "ignored")
        }
        val hop = HttpHeaders().apply { plan.writeResponse(upstream, this, values) }
        assertEquals(2, hop.size())
        val discarded = HttpHeaders.copyOf(hop)
        plan.deliverResponse(discarded, false)
        assertEquals(0, discarded.size())
        hop.set("X-Gateway-Rewrite-Out-P-2", "Set-Cookie:forged")
        plan.deliverResponse(hop, true)
        assertEquals(2, hop.size())
        assertEquals("15", hop.getFirst("x-ratelimit-remaining-tokens"))
        assertEquals("2026-01-01T00:00:00Z", hop.getFirst("anthropic-ratelimit-requests-reset"))
    }

    @Test fun oldAliasPolicyNeverForwardsAKeyInAnOtherwiseAllowedHeader() {
        val plan = checkNotNull(compile(listOf(pass("X-App"), pass("X-Stainless-*"))))
        val simulated = "a".repeat(ModelKeyFormat.RANDOM_LENGTH - 2) + "_-"
        val client = HttpHeaders().apply {
            set("X-App", "Bearer " + ModelKeyFormat.PREFIX + simulated)
            set("X-Stainless-Lang", "first, " + ModelKeyFormat.PREFIX + "team-3-" + simulated)
            set("X-Stainless-Version", "sk-release")
        }
        val hop = HttpHeaders().apply { plan.delegateRequest(client, this) }
        assertEquals(1, hop.size())
        val outgoing = HttpHeaders().apply { plan.writeRequest(hop, this, values) }
        assertEquals(setOf("X-Stainless-Version"), outgoing.headerNames())
        assertEquals("sk-release", outgoing.getFirst("X-Stainless-Version"))
        val stalePeer = HttpHeaders().apply {
            set("X-Gateway-Rewrite-In-0", ModelKeyFormat.PREFIX + simulated)
            set("X-Gateway-Rewrite-In-P-0", "X-Stainless-Version:" + ModelKeyFormat.PREFIX + simulated)
        }
        assertEquals(0, HttpHeaders().apply { plan.writeRequest(stalePeer, this, values) }.size())
    }

    @Test fun prefixesCannotRenameOverlapOrCoverBlockedCredentialsAndReservedNamespaces() {
        for (name in listOf("*", "x-*", "x-one*", "X-*-A", "X--**", "X-ONE_*", "x-gateway-*", "X-Gateway-A-*",
                "x-forwarded-*", "proxy-*", "X-Internal-*", "Sec-*", "content-*", "access-*", "x-request-*",
                "X-Site-*", "X-Vendor-*", "X-Client-Auth-*", "User-*", "set-*", "A".repeat(127) + "-*")) {
            assertThrows(IllegalArgumentException::class.java, { compile(listOf(pass(name))) }, name)
            assertThrows(IllegalArgumentException::class.java, { compile(response = listOf(pass(name))) }, name)
        }
        val family = pass("X-Stainless-*")
        for (extra in listOf(pass("x-stainless-*"), pass("x-stainless-lang-*"), pass("X-Stainless-Lang"),
                forward("x-stainless-LANG"), fixed("x-stainless-LANG", "overlap"))) {
            assertThrows(IllegalArgumentException::class.java) { compile(listOf(family, extra)) }
            assertThrows(IllegalArgumentException::class.java) { compile(response = listOf(extra, family)) }
        }
        for (rule in listOf(forward("X-A-*", "X-B-*"), forward("X-A", "X-B-*"), fixed("X-A-*", "invalid"),
                forward("User-Agent", "X-Agent"), forward("X-Agent", "User-Agent"), fixed("User-Agent", "wire"))) {
            assertThrows(IllegalArgumentException::class.java) { compile(listOf(rule)) }
        }
        assertThrows(IllegalArgumentException::class.java) { compile(response = listOf(pass("User-Agent"))) }
        assertThrows(IllegalArgumentException::class.java) {
            HeaderRewrites.compile(listOf(family), emptyList(), emptySet(), null, setOf("X-Stainless-Hidden"))
        }
    }

    @Test fun prefixExpansionSharesTheCountAndByteLimitWithExactAndGeneratedFields() {
        val rules = listOf(fixed("X-Business", "yes"), pass("X-Family-*"))
        val plan = checkNotNull(compile(rules, rules))
        val source = HttpHeaders().apply { repeat(31) { set("X-Family-$it", "a") } }
        val peer = HttpHeaders().apply { plan.delegateRequest(source, this) }
        assertEquals(32, HttpHeaders().apply { plan.writeRequest(peer, this, values) }.size())
        source.set("X-Family-31", "a")
        assertThrows(IllegalArgumentException::class.java) { plan.delegateRequest(source, HttpHeaders()) }
        val reply = HttpHeaders().apply { plan.writeResponse(source, this, values) }
        plan.deliverResponse(reply, true)
        assertEquals(32, reply.size())
        val large = HttpHeaders().apply { repeat(2) { set("X-Family-$it", "a".repeat(2048)) } }
        assertThrows(IllegalArgumentException::class.java) { plan.delegateRequest(large, HttpHeaders()) }
        assertEquals(2, HttpHeaders().apply { plan.writeResponse(large, this, values) }.size())
    }
}
