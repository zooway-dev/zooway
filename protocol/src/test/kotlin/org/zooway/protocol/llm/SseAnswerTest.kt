package org.zooway.protocol.llm

import org.zooway.protocol.llm.dialect.AnthropicMessagesClient
import org.zooway.protocol.llm.dialect.GeminiClient
import org.zooway.protocol.llm.dialect.OpenAiChatClient
import org.zooway.protocol.llm.dialect.OpenAiResponsesClient
import org.zooway.protocol.llm.sse.SseAnswer
import org.zooway.protocol.llm.transport.NativeChatExchange
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

internal class SseAnswerTest {
    private val mapper = JsonMapper.shared()

    private val transport = NativeChatExchange { _, _, _, _, _ -> error("unexpected network call") }
    private val adapters = listOf(OpenAiChatClient(transport), OpenAiResponsesClient(transport), AnthropicMessagesClient(transport),
        GeminiClient(transport)).associateBy { it.protocol }

    private inner class Stream(protocol: String) {
        val rows = mutableListOf<JsonNode>()
        val answer = SseAnswer(protocol, mapper, adapters.getValue(protocol)::captureAnswer) { index, bytes ->
            assertEquals(rows.size.toLong(), index)
            rows.add(mapper.readTree(bytes))
        }.also { it.start() }
        fun event(name: String?, data: String) = answer.accept(name, mapper.readTree(data) as ObjectNode)
        fun finish(reason: String = "done", completed: Boolean = true, detached: Boolean = false) =
            answer.finish(reason, mapper.createObjectNode().put("total_tokens", 21), 42, completed, detached)
        fun values(type: String) = rows.flatMap { it.path("parts").toList() }.filter { it.path("type").asString() == type }
    }

    @Test fun `chat merges 96 envelopes and keeps other choices thinking extensions and late usage`() {
        val s = Stream("openai-chat")
        repeat(96) { s.event(null, """{"id":"same","object":"chat.completion.chunk","choices":[{"index":0,"delta":{"content":"x "},"finish_reason":null}]}""") }
        s.event(null, """{"choices":[{"index":1,"delta":{"reasoning_content":"想","tool_calls":[{"index":0,"id":"c1","function":{"name":"lookup","arguments":"{}}"} }]},"finish_reason":"tool_calls"}],"custom_details":{"mode":"real"}}""")
        assertTrue(s.rows.isEmpty())
        s.finish(detached = true)
        assertEquals(1, s.rows.size)
        assertEquals("x ".repeat(96), s.values("text").single().path("value").asString())
        assertEquals("想", s.values("reasoning").single().path("value").asString())
        assertEquals("lookup", s.values("tool_name").single().path("value").asString())
        assertEquals("real", s.values("native").single().at("/value/custom_details/mode").asString())
        assertEquals("tool_calls", s.rows[0].path("finishReasons").path("choices/1").asString())
        assertEquals(21, s.rows[0].at("/usage/total_tokens").asInt())
        assertEquals(42, s.rows[0].path("ttftMs").asInt())
        assertTrue(s.rows[0].path("downstreamDetached").asBoolean())
        assertFalse(s.rows[0].path("interrupted").asBoolean())
    }

    @Test fun `responses authoritative final does not repeat a delta and restores missing final-only items`() {
        val s = Stream("openai-responses")
        s.event("response.output_text.delta", """{"output_index":0,"content_index":0,"delta":"你好"}""")
        s.event("response.output_text.done", """{"text":"你好"}""")
        s.event("response.content_part.done", """{"part":{"type":"output_text","text":"你好"}}""")
        s.event("response.completed", """{"response":{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"你好"}]},{"type":"function_call","name":"run","arguments":"{}"},{"type":"reasoning","summary":[{"type":"summary_text","text":"原因"}]}]}}""")
        s.finish()
        assertEquals("你好", s.values("text").single().path("value").asString())
        assertEquals("run", s.values("tool_name").single().path("value").asString())
        assertEquals("{}", s.values("tool_arguments").single().path("value").asString())
        assertEquals("原因", s.values("reasoning_summary").single().path("value").asString())
    }

    @Test fun `anthropic unfinished stream retains independent blocks and ends once`() {
        val s = Stream("anthropic-messages")
        s.event("content_block_delta", """{"index":0,"delta":{"type":"thinking_delta","thinking":"思考"}}""")
        s.event("content_block_delta", """{"index":1,"delta":{"type":"text_delta","text":"部分"}}""")
        s.event("content_block_start", """{"index":2,"content_block":{"type":"tool_use","id":"t","name":"call","input":{}}}""")
        s.event("content_block_delta", """{"index":2,"delta":{"type":"input_json_delta","partial_json":"{"}}""")
        s.finish("shutdown", completed = false)
        s.finish("deadline", completed = false)
        s.event("content_block_delta", """{"index":1,"delta":{"type":"text_delta","text":"too late"}}""")
        assertEquals("思考", s.values("reasoning").single().path("value").asString())
        assertEquals("部分", s.values("text").single().path("value").asString())
        assertEquals("{", s.values("tool_arguments").single().path("value").asString())
        assertEquals("shutdown", s.rows.single().path("reason").asString())
        assertTrue(s.rows.single().path("interrupted").asBoolean())
    }

    @Test fun `gemini candidate media and function results survive alongside a completed EOF`() {
        val s = Stream("google-gemini")
        s.event(null, """{"candidates":[{"index":1,"content":{"parts":[{"text":"think","thought":true},{"text":"visible"},{"inlineData":{"mimeType":"image/png","data":"eA=="}},{"functionCall":{"name":"run","args":{"x":1}}}]},"finishReason":"STOP"}]}""")
        s.finish("eof", completed = false)
        assertFalse(s.rows.single().path("interrupted").asBoolean())
        assertEquals("STOP", s.rows.single().path("finishReasons").path("candidates/1").asString())
        assertEquals("think", s.values("reasoning").single().path("value").asString())
        assertEquals("visible", s.values("text").single().path("value").asString())
        assertEquals("eA==", s.values("media").single().at("/value/data").asString())
        assertEquals(1, s.values("tool_call").single().at("/value/args/x").asInt())
    }

    @Test fun `long responses snapshot is stored once and a later correction replaces just that field`() {
        val s = Stream("openai-responses")
        val text = "0123456789".repeat(1000)
        s.event("response.output_text.delta", """{"delta":"$text"}""")
        s.event("response.output_text.done", """{"text":"$text"}""")
        s.event("response.output_item.done", """{"item":{"type":"message","content":[{"type":"output_text","text":"$text"}]}}""")
        s.event("response.completed", """{"response":{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"corrected"}]}]}}""")
        s.finish()
        assertEquals(listOf(text, "corrected"), s.values("text").map { it.path("value").asString() })
        assertEquals("replace", s.values("text").last().path("op").asString())
    }

    @Test fun `an unparseable or unfinished event records the gap and never invents missing text`() {
        val s = Stream("openai-chat")
        s.event(null, """{"choices":[{"delta":{"content":"known"}}]}""")
        s.answer.issue(2, "event_too_large")
        s.answer.issue(2, "invalid_event")
        s.answer.piece(2, 1024, complete = false)
        s.answer.piece(2, 44, complete = false)
        s.finish("upstream_error", completed = false)
        val row = s.rows.single()
        assertTrue(row.path("interrupted").asBoolean())
        assertTrue(row.path("projectionIncomplete").asBoolean())
        assertEquals("event_too_large", row.path("lastIssue").asString())
        assertEquals(1, row.path("invalidEvents").asInt())
        assertEquals(1068L, row.path("unfinishedBytes").asLong())
        assertEquals("known", s.values("text").single().path("value").asString())
    }

    @Test fun `long streams checkpoint before completion and report partial EOF`() {
        val s = Stream("openai-chat")
        val delta = "界".repeat(3072)
        repeat(15) { s.event(null, """{"choices":[{"delta":{"content":"$delta"}}]}""") }
        assertTrue(s.rows.size >= 4)
        s.finish("eof", completed = false)
        assertEquals(delta.repeat(15), s.values("text").joinToString("") { it.path("value").asString() })
        assertTrue(s.rows.last().path("interrupted").asBoolean())
        assertTrue(s.rows.dropLast(1).all { !it.path("final").asBoolean() })
        assertTrue(s.rows.last().path("final").asBoolean())
    }
}
