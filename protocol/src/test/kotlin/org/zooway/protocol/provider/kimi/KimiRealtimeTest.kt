package org.zooway.protocol.provider.kimi

import org.zooway.common.catalog.ChatApi
import org.zooway.protocol.TestProviders
import org.zooway.protocol.catalog.UpstreamAuth
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.llm.dialect.OpenAiChatTokenUsage
import org.zooway.protocol.llm.validation.RequestProfiles
import org.zooway.protocol.transport.OutboundHeaders
import org.zooway.protocol.transport.UpstreamProxy
import java.net.URI
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

internal class KimiRealtimeTest {
    private val mapper = JsonMapper.builder().build()
    private fun obj(json: String) = mapper.readTree(json) as ObjectNode

    @Test fun `input totals include both cache reads and writes while reasoning belongs to output`() {
        val chat = KimiChatTokenUsage()
        val usage = obj("""{"prompt_tokens":100,"cached_tokens":15,"completion_tokens":25,"total_tokens":125,
            "prompt_tokens_details":{"cached_tokens":15,"cache_write_tokens":60},"completion_tokens_details":{"reasoning_tokens":8}}""")
        val result = chat.forRequest(obj("""{"prompt_cache_options":{"ttl":"1h"}}"""))(usage)
        assertEquals("consistent", result["status"].asString())
        assertEquals(85, result["cacheMissTokens"].intValue())
        assertEquals(60, result["cacheWriteTokens"].intValue())
        assertEquals(60, result["cacheWrite1hTokens"].intValue())
        assertEquals(0, chat.forRequest(obj("{}"))(usage)["cacheWrite1hTokens"].intValue())
        assertTrue(chat.reconcile(usage)["cacheWrite1hTokens"].isNull)
        val conflicts = usage.deepCopy().put("cached_tokens", 12)
        assertEquals("inconsistent", chat.reconcile(conflicts)["status"].asString())

        val responses = obj("""{"input_tokens":28,"output_tokens":6,"total_tokens":34,
            "input_tokens_details":{"cached_tokens":8,"cache_write_tokens":10}}""")
        val normal = KimiResponsesTokenUsage().forRequest(obj("{}"))(responses)
        assertEquals(20, normal["cacheMissTokens"].intValue())
        assertEquals(0, normal["cacheWrite1hTokens"].intValue())
        val messages = obj("""{"input_tokens":10,"cache_read_input_tokens":8,"cache_creation_input_tokens":10,"output_tokens":6,
            "cache_creation":{"ephemeral_5m_input_tokens":3,"ephemeral_1h_input_tokens":7}}""")
        val native = KimiMessagesTokenUsage().forRequest(obj("{}"))(messages)
        assertEquals("consistent", native["status"].asString())
        assertEquals(28, native["inputTokens"].intValue())
        assertEquals(20, native["cacheMissTokens"].intValue())
        assertEquals(7, native["cacheWrite1hTokens"].intValue())
        messages.withObjectProperty("cache_creation").put("ephemeral_1h_input_tokens", 9)
        assertEquals("inconsistent", KimiMessagesTokenUsage().reconcile(messages)["status"].asString())
    }

    @Test fun `complete Kimi Chat usage reports zero cache reads by omitting both aliases`() {
        val chat = KimiChatTokenUsage()
        val cold = obj("""{"prompt_tokens":309,"completion_tokens":82,"total_tokens":391,"prompt_tokens_details":{"cache_write_tokens":256}}""")
        val original = cold.deepCopy()
        val counts = chat.forRequest(obj("""{"prompt_cache_options":{"ttl":"1h"}}"""))(cold)
        assertEquals("consistent", counts["status"].asString())
        assertEquals(0, counts["cacheHitTokens"].intValue())
        assertEquals(309, counts["cacheMissTokens"].intValue())
        assertEquals(256, counts["cacheWriteTokens"].intValue())
        assertEquals(256, counts["cacheWrite1hTokens"].intValue())
        assertTrue(counts["derived"].any { it.asString() == "cacheHitTokens" })
        assertEquals(original, cold)
        val batch = chat.reconcile(cold)
        assertEquals("consistent", batch["status"].asString())
        assertTrue(batch["cacheWrite1hTokens"].isNull)

        val zeroWrites = obj("""{"prompt_tokens":89,"completion_tokens":23,"total_tokens":112,
            "completion_tokens_details":{"reasoning_tokens":10},"prompt_tokens_details":{"cache_write_tokens":0}}""")
        val zero = chat.reconcile(zeroWrites)
        assertEquals("consistent", zero["status"].asString())
        assertEquals(89, zero["inputTokens"].intValue())
        assertEquals(0, zero["cacheHitTokens"].intValue())
        assertEquals(89, zero["cacheMissTokens"].intValue())
        assertEquals(0, zero["cacheWriteTokens"].intValue())
        assertEquals(23, zero["outputTokens"].intValue())
        assertEquals(112, zero["totalTokens"].intValue())

        val withoutInput = chat.reconcile(zeroWrites.deepCopy().apply { remove("prompt_tokens") })
        assertEquals("incomplete", withoutInput["status"].asString())
        assertTrue(withoutInput["cacheHitTokens"].isNull)
        assertEquals("incomplete", OpenAiChatTokenUsage().reconcile(cold)["status"].asString())
        val responses = obj("""{"input_tokens":309,"output_tokens":82,"total_tokens":391,"input_tokens_details":{"cache_write_tokens":256}}""")
        val messages = obj("""{"input_tokens":53,"output_tokens":82,"cache_creation_input_tokens":256}""")
        for (other in listOf(KimiResponsesTokenUsage().reconcile(responses), KimiMessagesTokenUsage().reconcile(messages))) {
            assertEquals("incomplete", other["status"].asString())
            assertTrue(other["cacheHitTokens"].isNull)
        }
    }

    @Test fun `unknown and inconsistent Kimi Chat evidence retain the reported counts`() {
        val chat = KimiChatTokenUsage()
        fun usage(details: String) = obj("""{"prompt_tokens":309,"completion_tokens":82,"total_tokens":391,"prompt_tokens_details":$details}""")
        fun check(raw: ObjectNode, status: String) {
            val counts = chat.reconcile(raw)
            assertEquals(status, counts["status"].asString(), raw.toString())
            assertTrue(counts["cacheHitTokens"].isNull)
            assertFalse(counts["derived"].any { it.asString() == "cacheHitTokens" })
        }

        val cold = usage("""{"cache_write_tokens":256}""")
        check(cold.deepCopy().apply { remove("total_tokens") }, "incomplete")
        check(cold.deepCopy().apply { remove("prompt_tokens_details") }, "incomplete")
        check(cold.deepCopy().putNull("cached_tokens"), "incomplete")
        check(usage("""{"cache_write_tokens":256,"cached_tokens":null}"""), "incomplete")
        check(usage("{}"), "incomplete")
        check(usage("""{"cache_write_tokens":null}"""), "incomplete")
        for (write in listOf("-1", "310", "9223372036854775808", "\"256\"")) {
            check(usage("""{"cache_write_tokens":$write}"""), "inconsistent")
        }
        check(usage("""{"cache_write_tokens":256,"cached_tokens":-1}"""), "inconsistent")
        check(cold.deepCopy().put("total_tokens", 390), "inconsistent")
    }

    @Test fun `native schemas validate effort and only allow media independent of the shared provider account`() {
        val names = ChatApi.entries.map(ChatApi::profile) + listOf("kimi-chat", "kimi-responses", "kimi-messages")
        val profiles = RequestProfiles(names.associateWith { "classpath:validation/$it.json" }, emptyMap(), mapper, TestProviders.formatProviders)
        val endpoint = UpstreamEndpoint("endpoint", "provider", "kimi-k3", null, URI("http://127.0.0.1"), "TEST_KEY",
            OutboundHeaders.compile("endpoint", emptyMap(), emptyMap()), UpstreamProxy(), UpstreamAuth.BEARER, true)
        fun check(api: ChatApi, profile: String, json: String) = profiles.validate(obj(json), api, null, endpoint, profile)
        val chat = """{"model":"kimi-k3","messages":[{"role":"user","content":"literal ms://example"}],"temperature":1,"top_p":0.95}"""
        check(ChatApi.CHAT_COMPLETIONS, "kimi-chat", chat)
        for (extra in listOf(""""reasoning_effort":"medium"""", """"thinking":null""", """"prompt_cache_options":{"ttl":"1d"}""")) {
            assertThrows(ResponseStatusException::class.java) { check(ChatApi.CHAT_COMPLETIONS, "kimi-chat", chat.dropLast(1) + "," + extra + "}") }
        }
        fun chatMedia(url: String) = """{"model":"kimi-k3","messages":[{"role":"user","content":[{"type":"video_url","video_url":$url}]}]}"""
        check(ChatApi.CHAT_COMPLETIONS, "kimi-chat", chatMedia("""{"url":"data:video/mp4;base64,AA=="}"""))
        for (url in listOf(""""ms://file-uploaded-by-another-team"""", """{"url":"ms://file-uploaded-by-another-team"}""",
            """{"url":"https://example.test/remote-video.mp4"}""")) {
            assertThrows(ResponseStatusException::class.java) { check(ChatApi.CHAT_COMPLETIONS, "kimi-chat", chatMedia(url)) }
        }
        val input = """{"model":"kimi-k3","input":"hello","reasoning":{"effort":"max"}}"""
        check(ChatApi.RESPONSES, "kimi-responses", input)
        assertThrows(ResponseStatusException::class.java) {
            check(ChatApi.RESPONSES, "kimi-responses", input.dropLast(1) + ""","previous_response_id":"prior"}""")
        }
        assertThrows(ResponseStatusException::class.java) {
            check(ChatApi.RESPONSES, "kimi-responses", """{"model":"kimi-k3","input":[{"type":"function_call_output","call_id":"x",
                "output":[{"type":"input_image","file_id":"private"}]}]}""")
        }
        val message = """{"model":"kimi-k3","messages":[{"role":"user","content":"hi"}],"max_tokens":1,"output_config":{"effort":"low"}}"""
        check(ChatApi.MESSAGES, "kimi-messages", message)
        assertThrows(ResponseStatusException::class.java) { check(ChatApi.MESSAGES, "kimi-messages", message.replace("tokens\":1", "tokens\":0")) }
        assertThrows(ResponseStatusException::class.java) {
            check(ChatApi.MESSAGES, "kimi-messages", """{"model":"kimi-k3","max_tokens":10,"messages":[{"role":"user","content":[
                {"type":"tool_result","tool_use_id":"id","content":[{"type":"image","source":{"type":"url","url":"ms://private"}}]}]}]}""")
        }
    }
}
