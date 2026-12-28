package org.zooway.common.catalog.rewrite

import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.RewriteRules.Body
import org.zooway.common.observability.AttemptRef
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

internal class BodyRewritesTest {
    private val mapper = JsonMapper.builder().build()
    private val chat = ChatApi.CHAT_COMPLETIONS
    private val values = RewriteValues(AttemptRef("request", "first"), "public", Instant.ofEpochMilli(123456789))
    private val limits = mapOf(chat to "max_tokens", ChatApi.MESSAGES to "max_tokens",
        ChatApi.RESPONSES to "max_output_tokens", ChatApi.GEMINI to "generationConfig.maxOutputTokens")

    private fun obj(json: String) = mapper.readValue(json, ObjectNode::class.java)
    private fun field(path: String, json: String = "1", op: String = "set") = Body(op, path, mapper.readTree(json), null, null)
    private fun delete(path: String) = Body("delete", path, null, null, null)
    private fun compile(api: ChatApi, vararg rules: Body) = checkNotNull(BodyRewrites.compile(api, rules.toList()))
    private fun invalid(api: ChatApi, vararg rules: Body) {
        assertThrows(IllegalArgumentException::class.java, { compile(api, *rules) }, rules.first().path())
    }

    @Test fun defaultsPreserveZeroFalseAndEmptyAndGenerateTypedValues() {
        assertNull(BodyRewrites.compile(chat, emptyList()))
        val request = obj("""{"temperature":0,"top_p":null,"store":false,"user":"","vendor":{"debug":1}}""")
        val rules = compile(chat, field("temperature", "1", "default"), field("top_p", "0.6", "default"),
            field("store", "true", "default"), field("user", "\"other\"", "default"), delete("vendor.debug"),
            delete("unused.nested"), field("enable_thinking", "true"),
            Body("set", "metadata.sent", null, null, "unix-millis"),
            Body("set", "metadata.display", null, "\${unix_millis}", null),
            Body("default", "metadata.trace", null, "req_\${request_id}_\${attempt_id}", null))
        rules.strip(request)
        assertFalse(request.path("vendor").has("debug"))
        assertFalse(request.has("metadata"))
        rules.inject(request, values, null)
        assertEquals(0, request.path("temperature").intValue())
        assertEquals(0.6, request.path("top_p").doubleValue())
        assertFalse(request.path("store").booleanValue())
        assertEquals(mapper.stringNode(""), request.path("user"))
        assertTrue(request.path("enable_thinking").booleanValue())
        assertFalse(request.path("vendor").has("debug"))
        assertFalse(request.has("unused"))
        assertTrue(request.at("/metadata/sent").isIntegralNumber)
        assertEquals(123456789L, request.at("/metadata/sent").longValue())
        assertEquals(mapper.stringNode("123456789"), request.at("/metadata/display"))
        assertEquals(mapper.stringNode("req_request_first"), request.at("/metadata/trace"))
    }

    @Test fun capsUseTheActualProtocolAndNeverIncreaseTheLimit() {
        for ((api, path) in limits) {
            val limit = field(path, "7", "capOutput")
            val rules = compile(api, limit)
            val request = obj("{}")
            val pointer = "/" + path.replace('.', '/')
            rules.inject(request, values, 9)
            assertEquals(7L, request.at(pointer).longValue(), path)
            rules.inject(request, values, 3)
            assertEquals(3L, request.at(pointer).longValue(), path)
            rules.inject(request, values, null)
            assertEquals(3L, request.at(pointer).longValue(), path)
            for (bad in listOf("0", "-1", "1.5", "\"2\"", "9223372036854775808")) invalid(api, field(path, bad, "capOutput"))
            invalid(api, Body("capOutput", path, null, null, "unix-seconds"))
            invalid(api, limit, limit)
            invalid(api, field("temperature", "1", "capOutput"))
        }
        val request = obj("""{"max_completion_tokens":8}""")
        compile(chat, field("max_tokens", "5", "capOutput")).inject(request, values, null)
        assertEquals(5L, request.get("max_completion_tokens").longValue())
        assertFalse(request.has("max_tokens"))
        request.put("max_tokens", 2)
        compile(chat, field("max_completion_tokens", "9", "capOutput")).inject(request, values, null)
        assertEquals(2L, request.get("max_completion_tokens").longValue())
        assertFalse(request.has("max_tokens"))
        val zero = obj("""{"max_tokens":0}""")
        compile(ChatApi.MESSAGES, field("max_tokens", "8", "capOutput")).inject(zero, values, null)
        assertEquals(0L, zero.get("max_tokens").longValue())
        invalid(chat, field("max_tokens", "7", "capOutput"), field("max_completion_tokens", "6", "capOutput"))
        invalid(ChatApi.MESSAGES, field("max_completion_tokens", "1", "capOutput"))
    }

    @Test fun aliasesProtectedAncestorsAndNestedWritesAreRejectedBeforeInstallation() {
        val blocked = listOf("model", "MODEL", "stream", "streamOptions", "stream_options.include_usage", "usage",
            "input", "messages.foo", "contents", "instructions", "system", "system_instruction", "tools", "toolChoice",
            "tool_config", "response_format", "output_config.format", "text.format", "n", "best_of", "candidateCount",
            "service_tier", "thinking.budget_tokens", "thinkingBudget", "reasoning.effort", "extra_body.maxTokens",
            "max_tokens", "max_completion_tokens", "max_output_tokens", "generationConfig", "generation_config.temperature",
            "generationConfig.maxOutputTokens", "generationConfig.candidateCount", "generationConfig.thinkingConfig",
            "generationConfig.response_json_schema", "previous_response_id", "enable_search", "web_search_options",
            "generationConfig.functionDeclarations", "function_calling_config", "tool_definitions", "structured_outputs",
            "thinking_level", "extra_body.reasoning_max_tokens", "thinking_token_budget", "vendor.jsonSchema",
            "cachedContent", "mcp_servers", "messages[0]", "__proto__.flag", "constructor.proto", "data.*", "x.0")
        for (api in limits.keys) for (name in blocked) {
            invalid(api, field(name))
            invalid(api, field(name, op = "default"))
            invalid(api, delete(name))
            if (name != limits[api] && !(api == chat && name == "max_completion_tokens"))
                invalid(api, field(name, op = "capOutput"))
        }
        invalid(ChatApi.SYSTEM_ONE, field("temperature"))
        invalid(ChatApi.MESSAGES, field("anthropic_version"))
        invalid(ChatApi.RESPONSES, field("store", "true"))
        invalid(ChatApi.RESPONSES, delete("store"))
        invalid(ChatApi.GEMINI, field("generationConfig.responseMimeType"))
        invalid(chat, field("enable_thinking", "\"false\""))
        invalid(chat, field("user", "1"))
        invalid(chat, field("seed", "1.1"))
        invalid(chat, field("max_tokens", "10", "limit"))
        invalid(chat, field("metadata.constructor"))
        invalid(chat, field("metadata.vendor.model"))
        compile(chat, field("metadata.model", "\"label\""), field("metadata.text", "\"caption\""))
        compile(ChatApi.RESPONSES, field("store", "false"))
        compile(ChatApi.GEMINI, field("generationConfig.temperature", "0.2"))
    }

    @Test fun boundedProgramsRejectOverlapsDeepPathsAndOversizedRenderedTrees() {
        for (path in listOf("", ".a", "a..b", "a.", "a.b.c.d.e", "a".repeat(129), "with space")) invalid(chat, field(path))
        invalid(chat, delete("a"), field("a.b"))
        invalid(chat, field("a.b"), field("a"))
        invalid(chat, field("a"), field("a"))
        invalid(chat, field("a", "true", "delete"))
        invalid(chat, field("a", "{}"))
        invalid(chat, field("a", "[]"))
        invalid(chat, *Array(33) { field("a$it") })
        invalid(chat, *Array(9) { field("a$it", "\"" + "x".repeat(2048) + "\"") })
        compile(chat, *Array(32) { field("a$it") })
        val expanded = compile(chat, *Array(9) { Body("set", "a$it", null, null, "public-model") })
        assertThrows(IllegalArgumentException::class.java) {
            expanded.inject(obj("{}"), RewriteValues(values.attempt, "x".repeat(2048)), null)
        }
        val scalar = obj("""{"vendor":0}""")
        assertThrows(IllegalArgumentException::class.java) { compile(chat, field("vendor.a")).inject(scalar, values, null) }
        val gemini = compile(ChatApi.GEMINI, field("generationConfig.maxOutputTokens", "6", "capOutput"))
        for (alias in listOf("""{"generation_config":{}}""", """{"generationConfig":{"max_output_tokens":2}}""")) {
            assertThrows(IllegalArgumentException::class.java) { gemini.inject(obj(alias), values, null) }
        }
    }
}
