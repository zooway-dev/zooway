package org.zooway.common.catalog.rewrite

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.RuntimeCatalog.Transport
import org.zooway.common.observability.AttemptRef
import java.time.Instant
import java.util.UUID
import tools.jackson.databind.json.JsonMapper

internal class RewriteValueTest {
    private val mapper = JsonMapper.builder().build()
    private val now = Instant.parse("2026-12-25T01:02:03.456Z")
    private val first = RewriteValues(AttemptRef("r", "a"), "public", now)
    private val next = RewriteValues(AttemptRef("r", "b"), "public", now.plusSeconds(1))
    private fun generate(name: String) = RewriteValue.compile(null, null, name)
    private fun template(pattern: String) = RewriteValue.compile(null, pattern, null)
    private fun parse(json: String) = mapper.readValue(json, Transport::class.java)

    @Test fun typedClocksAndSharedIdentifiersAreScopedToAnAttempt() {
        assertEquals(now.toEpochMilli(), generate("unix-millis").json(first).longValue())
        assertEquals(now.epochSecond, generate("unix-seconds").json(first).longValue())
        assertEquals("Fri, 25 Dec 2026 01:02:03 GMT", generate("http-date").text(first))
        assertEquals(now.toString(), generate("iso-8601-utc").text(first))
        val custom = template("at \${time:Asia/Shanghai:yyyy-MM-dd HH:mm:ss.SSS} / \${public_model}")
        assertEquals("at 2026-12-25 09:02:03.456 / public", custom.text(first))
        val trace = template("\${request_id}:\${attempt_id}:\${unix_millis}")
        assertEquals("r:a:" + now.toEpochMilli(), trace.text(first))
        assertEquals("r:b:" + now.plusSeconds(1).toEpochMilli(), trace.text(next))
        assertTrue(trace.usesAttemptId)
        for (name in listOf("uuid-v4", "uuid-v7", "uuid-hex", "random-hex:31")) {
            val value = generate(name).text(first)
            assertEquals(value, template("\${" + name.replace('-', '_') + "}").text(first))
            assertNotEquals(value, generate(name).text(next))
        }
        assertEquals(4, UUID.fromString(generate("uuid-v4").text(first)).version())
        assertEquals(7, UUID.fromString(generate("uuid-v7").text(first)).version())
        assertEquals(32, generate("uuid-hex").text(first).length)
        assertEquals(31, generate("random-hex:31").text(first).length)
        assertEquals(1, generate("random-hex:1").text(first).length)
        assertEquals(64, generate("random-hex:64").text(first).length)
    }

    @Test fun invalidSourcesFailAtCompilationAndRenderCannotGrowUnbounded() {
        for (it in listOf("time:Bad/Zone:HH", "time:UTC:yyyy[MM]", "time:UTC:HHHH", "time:UTC:Y", "unknown",
            "random-hex:65", "random-hex:-1", "random-hex:0", "random-hex", "request-id:secret", "uuid", "KEY")) {
            assertThrows(IllegalArgumentException::class.java, { generate(it) }, it)
        }
        for (it in listOf("plain", "\${}", "\${\${request_id}}", "\${KEY}", "\${request_id + 1}", "\${attempt_id".padStart(2048),
            "\${uuid_v7}".repeat(17), "中".repeat(683) + "\${uuid_v7}")) {
            assertThrows(IllegalArgumentException::class.java, { template(it) }, it)
        }
        val long = template("\${public_model}".repeat(16))
        assertThrows(IllegalArgumentException::class.java) { long.text(RewriteValues(first.attempt, "x".repeat(129), now)) }
        assertThrows(IllegalArgumentException::class.java) { RewriteValue.compile(mapper.stringNode("x"), null, "uuid-v7") }
    }

    @Test fun absentAndExplicitlyDisabledGroupsSurviveTheCatalogWire() {
        val chat = ChatApi.CHAT_COMPLETIONS
        val defaults = parse("""{"rewrite":{"body":{"openai-chat":[{"op":"set","path":"user","generator":"request-id"}]},
            "responseHeaders":[{"name":"X-Trace","from":"x-request-id"}]}}""")
        val disabled = parse("""{"rewrite":{"body":{"openai-chat":[]},"responseHeaders":[]}}""")
        val wire = parse(mapper.writeValueAsString(disabled))
        assertNull(RewritePlan.compile(chat, null, null))
        assertNull(RewritePlan.compile(chat, defaults, wire))
        assertNull(RewritePlan.compile(ChatApi.SYSTEM_ONE, defaults, null))
        assertNull(RewritePlan.compile(ChatApi.GEMINI, defaults, null)?.body)
        assertNotNull(RewritePlan.compile(ChatApi.GEMINI, defaults, null)?.headers)
        val inherited = checkNotNull(RewritePlan.compile(chat, defaults, parse("""{"rewrite":{"responseHeaders":[]}}""")))
        assertNull(inherited.headers)
        val request = mapper.createObjectNode()
        checkNotNull(inherited.body).inject(request, first, null)
        assertEquals(mapper.stringNode("r"), request.get("user"))
    }
}
