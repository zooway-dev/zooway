package org.zooway.protocol.diagnostics

import org.zooway.common.i18n.UiLanguage
import org.zooway.common.catalog.ChatApi
import org.zooway.common.observability.AttemptRef
import org.zooway.protocol.TestProviders
import org.zooway.protocol.llm.transport.PrepaidRequestRejected
import org.zooway.protocol.llm.validation.RequestProfileRejection
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.json.JsonMapper

class NativeProbeFieldsTest {
    private val json = JsonMapper.builder().build()

    @Test fun `unsupported diagnostic protocol reports the requested language`() {
        for (language in UiLanguage.entries) {
            val error = assertThrows(ResponseStatusException::class.java) {
                diagnosticBody(json, ChatApi.SYSTEM_ONE, "follow", 64, emptySet(), language)
            }
            assertEquals(HttpStatus.BAD_REQUEST, error.statusCode)
            assertEquals(language.text("probe.unsupported"), error.reason)
        }
    }

    @Test fun `native probes encode the requested field and need response evidence`() {
        val gemini = diagnosticBody(json, ChatApi.GEMINI, "follow", 64,
            setOf("tools.functionDeclarations","generationConfig.responseSchema","generationConfig.thinkingConfig","systemInstruction","inlineData.image"))
        assertEquals("ping", gemini.at("/tools/0/functionDeclarations/0/name").asString())
        assertEquals("image/png", gemini.at("/contents/0/parts/1/inlineData/mimeType").asString())
        assertTrue(gemini.at("/generationConfig/responseSchema/properties/marker").isObject)
        assertTrue(gemini.at("/generationConfig/thinkingConfig/includeThoughts").asBoolean())
        val wire = json.readTree("""{"candidates":[{"content":{"parts":[{"functionCall":{"name":"ping"}}]}}]}""")
        assertTrue(nativeProbeObserved(ChatApi.GEMINI, "tools.functionDeclarations", wire, json))
        assertFalse(nativeProbeObserved(ChatApi.GEMINI, "generationConfig.responseSchema", wire, json))
        val messages = diagnosticBody(json, ChatApi.MESSAGES, "follow", 64,setOf("tools.input_schema","image.source"))
        assertTrue(messages.at("/tools/0/input_schema").isObject)
        assertEquals("base64", messages.at("/messages/0/content/1/source/type").asString())
        val responses = diagnosticBody(json, ChatApi.RESPONSES,"follow",64,setOf("tools.function","input_image","text.format"))
        assertEquals("function", responses.at("/tools/0/type").asString())
        assertEquals("json_schema", responses.at("/text/format/type").asString())
        assertTrue(responses.at("/input/0/content/1/image_url").asString().startsWith("data:image/png;base64,"))
    }

    @Test fun localBlockDoesNotDeclareSupplierUnsupported() {
        val attempt = AttemptRef("test-request", "test-attempt")
        val rule = RequestProfileRejection("deepseek-chat", HttpStatus.BAD_REQUEST, "Invalid request at /response_format/type (enum)")
        fun verdict(field: String?, failure: ResponseStatusException) =
            localProbeRejection(json, field, failure, attempt, System.nanoTime())
        for (failure in listOf(rule, PrepaidRequestRejected(rule))) {
            val result = requireNotNull(verdict("response_format.json_schema", failure))
            assertTrue(result.path("notDispatched").asBoolean())
            assertEquals("test-request", result.path("requestId").asString())
            val detail = result.path("verdict")
            assertEquals("deepseek-chat", detail.path("localProfile").asString())
            assertEquals(rule.reason, detail.path("detail").asString())
            assertEquals(400, detail.path("httpStatus").asInt())
            assertEquals("structuredOutput", detail.path("capability").asString())
            assertEquals("test-attempt", detail.path("attemptId").asString())
            assertTrue(detail.path("providerRequestId").isNull)
            assertEquals("blocked", detail.path("status").asString())
            assertFalse(detail.has("supported"))
            assertNull(verdict("base_liveness", failure))
            assertNull(verdict(null, failure))
        }
        for (status in listOf(HttpStatus.BAD_REQUEST, HttpStatus.UNAUTHORIZED, HttpStatus.PAYMENT_REQUIRED,
            HttpStatus.FORBIDDEN, HttpStatus.TOO_MANY_REQUESTS, HttpStatus.SERVICE_UNAVAILABLE)) {
            val operational = ResponseStatusException(status, "Admission or configuration failure")
            assertNull(verdict("image_url", operational))
            assertNull(verdict("image_url", PrepaidRequestRejected(operational)))
        }
    }

    @Test fun deepSeekToolsAndVisionNeedIndependentEvidence() {
        val api = ChatApi.CHAT_COMPLETIONS
        val fields = probeCases(api, TestProviders.transports.single { it.providerId == "deepseek-official" })
        assertEquals(10, fields.distinct().size)
        assertTrue(fields.containsAll(listOf("tools", "tool_choice.function")))
        assertEquals(9, probeCases(api, TestProviders.transports.single { it.providerId == "bailian-beijing" }).size)
        val automatic = diagnosticBody(json, api, "Call ping.", 64, setOf("tools"))
        val forced = diagnosticBody(json, api, "Call ping.", 64, setOf("tool_choice.function"))
        assertEquals(automatic.path("tools"), forced.path("tools"))
        assertFalse(automatic.has("tool_choice"))
        assertFalse(automatic.has("thinking"))
        assertEquals("disabled", forced.at("/thinking/type").asString())
        assertEquals("ping", forced.at("/tool_choice/function/name").asString())
        fun verdict(field: String, code: Int, response: String) = probeVerdict(json, api, field,
            json.createObjectNode().put("ok", code == 200).put("httpStatus", code).put("bodyText", response))
        val called = """{"choices":[{"message":{"tool_calls":[{"function":{"name":"ping"}}]}}]}"""
        assertTrue(verdict("tools", 200, called).path("supported").asBoolean(false))
        assertEquals("pass", verdict("tool_choice.function", 200, called).path("status").asString())
        val rejection = """{"error":{"code":"unsupported_parameter","param":"tools"}}"""
        assertFalse(verdict("tool_choice.function", 400, rejection).has("capability"))
        val local = RequestProfileRejection("prepaid-single-text-generation", HttpStatus.BAD_REQUEST, "text only")
        val blocked = localProbeRejection(json, "image_url", PrepaidRequestRejected(local),
            AttemptRef("test-request", "test-attempt"), System.nanoTime())!!.path("verdict")
        assertFalse(blocked.has("supported"))
        assertEquals("blocked", blocked.path("status").asString())
        val rejected = verdict("image_url", 400, """{"error":{"code":"unsupported_modality","param":"image_url"}}""")
        assertFalse(rejected.path("supported").asBoolean(true))
        assertFalse(verdict("image_url", 200, "{}").has("supported"))
        assertTrue(verdict("image_url", 200, """{"choices":[{"message":{"content":"red"}}]}""").path("supported").asBoolean(false))
    }

    @Test fun `unrelated invalid inputs and rate limits never exclude a feature`() {
        fun rejected(code: String, field: String) = fieldRejected("tools.function",
            json.readTree("""{"error":{"code":"$code","param":"$field"}}"""))
        assertTrue(rejected("unsupported_parameter","tools"))
        assertFalse(rejected("unsupported_parameter","tool_choice"))
        assertFalse(rejected("invalid_request","tools"))
    }
}
