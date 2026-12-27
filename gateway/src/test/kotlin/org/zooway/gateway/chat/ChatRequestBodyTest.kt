package org.zooway.gateway.chat

import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.GeminiAction
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

internal class ChatRequestBodyTest {
    private val mapper = JsonMapper.builder().build()

    @Test fun crossModelFailoverOnlyAcceptsSelfContainedText() {
        fun permits(api: ChatApi, fields: String) =
            ChatRequestBody.scan("""{"model":"public",$fields}""".toByteArray(), mapper, api).allowsMixedText(mapper)
        val prompt = """"messages":[{"role":"user","content":[{"type":"text","text":"你好"}]}]"""
        assertTrue(permits(ChatApi.CHAT_COMPLETIONS, """$prompt,"stream":true,"stream_options":{"include_usage":true}"""))
        assertTrue(permits(ChatApi.MESSAGES, """$prompt,"system":"Keep it short","max_tokens":500"""))
        assertTrue(permits(ChatApi.RESPONSES, """"input":"hello","store":false"""))
        assertTrue(permits(ChatApi.GEMINI, """"contents":[{"parts":[{"text":"hello"}]}],"generationConfig":{"maxOutputTokens":20}"""))
        assertFalse(permits(ChatApi.RESPONSES, """"input":"hi","previous_response_id":"prior""""))
        assertFalse(permits(ChatApi.RESPONSES, """"input":"hi","store":true"""))
        assertFalse(permits(ChatApi.GEMINI, """"contents":[{"parts":[{"fileData":{"fileUri":"sample"}}]}]"""))
        assertFalse(permits(ChatApi.CHAT_COMPLETIONS, """"messages":[{"role":"tool","content":"ok"}]"""))
        assertFalse(permits(ChatApi.MESSAGES, """$prompt,"tools":[{"name":"f","input_schema":{}}]"""))
        assertFalse(permits(ChatApi.CHAT_COMPLETIONS, """$prompt,"provider_extension":{"opaque":true}"""))
    }

    @Test fun searchAndImagesBothUseTheWindowButOnlyHostedSearchAddsACall() {
        fun scan(fields: String) = ChatRequestBody.scan("""{"model":"m",$fields}""".toByteArray(), mapper, ChatApi.RESPONSES)
        val tools = """"tools":[{"type":"web_search","external_web_access":false}]"""
        val image = """"input":[{"role":"user","content":[{"type":"input_image","image_url":"data:image/png;base64,AA=="}]}]"""
        for (request in listOf(scan(tools), scan("""$tools,$image"""))) {
            assertTrue(request.webSearch)
            assertNull(request.inputBytes(0))
        }
        assertFalse(scan(image).webSearch)
        assertNull(scan(image).inputBytes(0))
        assertTrue("vision" in scan(image).requiredCapabilities)
        val local = scan("""$tools,"tools":[{"name":"web_search","type":"function"}]""")
        assertFalse(local.webSearch)
        assertNotNull(local.inputBytes(0))
    }

    @Test fun localToolHistoryUsesUtf8BytesAndPrefix() {
        fun local(api: ChatApi, fields: String) {
            val bytes = """{"model":"m",$fields}""".toByteArray()
            val body = ChatRequestBody.scan(bytes, mapper, api)
            assertEquals(bytes.size + 17L, body.inputBytes(17), fields)
            assertTrue("tools" in body.requiredCapabilities, fields)
        }
        local(ChatApi.CHAT_COMPLETIONS, """"tools":[{"type":"function","function":{"name":"f",
            "parameters":{"properties":{"file_id":{"type":"string"}}}}}],"messages":[
            {"role":"assistant","tool_calls":[{"type":"function","function":{"name":"f","arguments":"{}"}}]},
            {"role":"tool","content":"晴，气温 21°C"},{"role":"function","content":[{"type":"text","text":"file_id"}]}]""")
        local(ChatApi.RESPONSES, """"tools":[{"name":"f","type":"function"}],"input":[
            {"type":"function_call","name":"f","arguments":"{}"},
            {"type":"function_call_output","output":[{"type":"input_text","text":"结果"}]}]""")
        local(ChatApi.RESPONSES, """"tools":[{"tools":[{"type":"function","name":"f"},
            {"type":"custom","name":"g"}],"name":"local","type":"namespace"}]""")
        local(ChatApi.CHAT_COMPLETIONS, """"tools":[{"type":"web_search"}],"tools":[{"type":"function","function":{"name":"f"}}],
            "enable_search":false,"attachments":[],"messages":[{"role":"assistant","audio":null,"content":"ok"}]""")
        local(ChatApi.MESSAGES, """"tools":[{"name":"f","input_schema":{}}],"system":[{"type":"text","text":"guide"}],
            "messages":[{"role":"assistant","content":[{"type":"tool_use","input":{"file_id":"plain data"}}]},
            {"role":"user","content":[{"type":"tool_result","content":[{"type":"text","text":"ok"}]}]}]""")
        local(ChatApi.GEMINI, """"tools":[{"functionDeclarations":[{"name":"f"}]}],
            "systemInstruction":{"parts":[{"text":"guide"}]},"contents":[{"parts":[{"functionCall":{"name":"f"}},
            {"functionResponse":{"name":"f","response":{"result":"ok"}}}]}]""")
    }

    @Test fun providerToolsAndNestedMediaKeepWindowEstimate() {
        fun expanded(api: ChatApi, fields: String) {
            val body = ChatRequestBody.scan("""{"model":"m",$fields}""".toByteArray(), mapper, api)
            assertNull(body.inputBytes(17), fields)
        }
        expanded(ChatApi.CHAT_COMPLETIONS, """"tools":[{"type":"function","function":{"name":"f"}},{"type":"deepseek_web_search"}]""")
        expanded(ChatApi.CHAT_COMPLETIONS, """"messages":[{"role":"tool","content":[{"type":"image_url","image_url":{"url":"image"}}]}]""")
        expanded(ChatApi.RESPONSES, """"tools":[{"type":"file_search"},{"type":"function","name":"f"}]""")
        expanded(ChatApi.RESPONSES, """"tools":[{"type":"namespace","name":"mixed","tools":[
            {"type":"function","name":"f"},{"type":"web_search"}]}]""")
        expanded(ChatApi.CHAT_COMPLETIONS, """"tools":[{"type":"function","function":{"name":"f"}}],"enable_search":true""")
        expanded(ChatApi.RESPONSES, """"input":[{"type":"function_call_output","output":[{"type":"input_file","file_id":"f"}]}]""")
        expanded(ChatApi.RESPONSES, """"previous_response_id":"prior","input":"continue"""")
        expanded(ChatApi.MESSAGES, """"tools":[{"type":"web_search_20250305","name":"web_search"}]""")
        expanded(ChatApi.MESSAGES, """"messages":[{"role":"user","content":[{"type":"tool_result","content":[{"type":"image"}]}]}]""")
        expanded(ChatApi.GEMINI, """"tools":[{"functionDeclarations":[{"name":"f"}],"googleSearch":{}}]""")
        expanded(ChatApi.GEMINI, """"contents":[{"parts":[{"functionResponse":{"parts":[{"fileData":{"fileUri":"remote"}}]}}]}]""")
    }

    private fun limit(api: ChatApi, fields: String) =
        ChatRequestBody.scan("""{"model":"m",$fields}""".toByteArray(), mapper, api).requestedMaxOutputTokens

    @Test fun `read only a positive native output cap at its protocol location`() {
        val chat = ChatApi.CHAT_COMPLETIONS
        assertEquals(12L, limit(chat, """"messages":[{"max_tokens":900}],"max_tokens":2,"max_tokens":12"""))
        assertEquals(13L, limit(chat, """"max_tokens":null,"max_completion_tokens":13"""))
        for (value in listOf("null", "0", "-2", "1.5", "\"12\"", "9223372036854775808", """{"max_tokens":4}""")) {
            assertNull(limit(chat, """"max_tokens":8,"max_tokens":$value"""), value)
        }
        assertEquals(14L, limit(ChatApi.RESPONSES, """"input":[{"max_output_tokens":2}],"max_output_tokens":14"""))
        assertNull(limit(ChatApi.RESPONSES, """"max_tokens":3"""))
        assertEquals(15L, limit(ChatApi.MESSAGES, """"max_tokens":15"""))
        assertNull(limit(ChatApi.MESSAGES, """"max_completion_tokens":3"""))
    }

    @Test fun `Gemini takes its route from the path and its cap from the last generationConfig`() {
        val bytes = """{"model":"body","stream":false,"maxOutputTokens":2,"generationConfig":{"maxOutputTokens":4},
            "generationConfig":{"unknown":{"maxOutputTokens":1},"maxOutputTokens":16}}""".toByteArray()
        val body = ChatRequestBody.scan(bytes, mapper, ChatApi.GEMINI, "path", GeminiAction.STREAM)
        assertSame(bytes, body.bytes)
        assertEquals("path", body.model)
        assertFalse(body.nonStreaming)
        assertEquals(16L, body.requestedMaxOutputTokens)
        assertNull(limit(ChatApi.GEMINI, """"generationConfig":{"maxOutputTokens":2},"generationConfig":{}"""))
    }

    @Test fun `capability routing uses protocol paths and ignores words inside prompts and tool arguments`() {
        fun needs(api: ChatApi, fields: String) = ChatRequestBody.scan("""{"model":"m",$fields}""".toByteArray(), mapper, api).requiredCapabilities
        assertEquals(setOf("vision", "tools"), needs(ChatApi.CHAT_COMPLETIONS,
            """"messages":[{"role":"user","content":[{"type":"image_url"}]}],"tools":[{"type":"function"}]"""))
        assertEquals(emptySet<String>(), needs(ChatApi.CHAT_COMPLETIONS,
            """"tools":[{}],"tools":[],"messages":[{"role":"user","content":"thinking image_url tools","tool_calls":[]}]"""))
        assertEquals(setOf("tools"), needs(ChatApi.RESPONSES,
            """"input":[{"type":"function_call","arguments":{"content":[{"type":"input_image"}]}}]"""))
        assertEquals(setOf("vision", "structuredOutput"), needs(ChatApi.RESPONSES,
            """"input":[{"role":"user","content":[{"type":"input_image"}]}],"text":{"format":{"type":"json_schema"}}"""))
        assertEquals(setOf("vision", "tools", "systemInstruction"), needs(ChatApi.MESSAGES,
            """"system":"guide","messages":[{"role":"user","content":[{"type":"tool_result","content":[{"type":"image"}]}]}]"""))
        assertEquals(setOf("vision", "thinking", "structuredOutput"), needs(ChatApi.GEMINI,
            """"contents":[{"parts":[{"inlineData":{"mimeType":"image/png","data":"x"}}]}],"generationConfig":{"thinkingConfig":{},"responseJsonSchema":{}}"""))
        assertEquals(emptySet<String>(), needs(ChatApi.GEMINI, """"contents":[{"parts":[{"inlineData":{"mimeType":"audio/pcm","data":"image"}},{"text":"tools"}]}]"""))
        assertEquals(emptySet<String>(), needs(ChatApi.MESSAGES, """"thinking":{"type":"disabled"}"""))
        assertEquals(emptySet<String>(), needs(ChatApi.RESPONSES, """"reasoning":{"effort":"none"}"""))
        assertEquals(emptySet<String>(), needs(ChatApi.GEMINI, """"generationConfig":{"thinkingConfig":{"thinkingBudget":0}}"""))
        assertEquals(emptySet<String>(), needs(ChatApi.CHAT_COMPLETIONS, """"reasoning_effort":"none""""))
    }
}
