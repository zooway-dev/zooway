package org.zooway.protocol.llm.validation

import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.common.delegation.PREPAID_MAX_OUTPUT_HEADER
import org.zooway.protocol.TestProviders
import org.zooway.protocol.batch.BatchEndpoint
import org.zooway.protocol.catalog.UpstreamAuth
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.diagnostics.diagnosticBody
import org.zooway.protocol.llm.ChatRoute
import org.zooway.protocol.llm.FixtureChatClient
import org.zooway.protocol.llm.conversion.ConversationConversion
import org.zooway.protocol.llm.dialect.AnthropicMessagesClient
import org.zooway.protocol.llm.dialect.GeminiClient
import org.zooway.protocol.llm.dialect.OpenAiChatClient
import org.zooway.protocol.llm.dialect.OpenAiResponsesClient
import org.zooway.protocol.llm.transport.NativeChatExchange
import org.zooway.protocol.llm.transport.StandardChatWire
import org.zooway.protocol.transport.OutboundHeaders
import org.zooway.protocol.transport.UpstreamProxy
import java.net.URI
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

internal class PrepaidTextRequestTest {
    private val mapper = JsonMapper.builder().build()
    private val names = ChatApi.entries.map { it.profile } + listOf("deepseek-chat", "bailian-chat", "bailian-messages", "bailian-responses")
    private val profiles = RequestProfiles(names.associateWith { "classpath:/validation/$it.json" }, emptyMap(), mapper,
        TestProviders.formatProviders)
    private val headers = HttpHeaders().apply { set(PREPAID_MAX_OUTPUT_HEADER, "32") }

    private fun body(fields: String) = mapper.readValue("""{"model":"public",$fields}""", ObjectNode::class.java)
    private val messages = """"messages":[{"role":"user","content":[{"type":"text","text":"hello"}]}]"""

    @Test fun `prepaid injects each native cap and retains a smaller explicit Chat cap`() {
        for ((api, field) in listOf(ChatApi.CHAT_COMPLETIONS to "max_tokens", ChatApi.RESPONSES to "max_output_tokens",
                ChatApi.MESSAGES to "max_tokens")) {
            val request = body(if (api == ChatApi.RESPONSES) """"input":"hello","store":false""" else messages)
            profiles.preparePrepaid(request, api, headers, "A")
            assertEquals(32L, request.get(field).longValue())
        }
        val request = body("""$messages,"max_tokens":null,"max_completion_tokens":7,"max_output_tokens":null,"stream":true""")
        profiles.preparePrepaid(request, ChatApi.CHAT_COMPLETIONS, headers, "A")
        assertEquals(7L, request.get("max_completion_tokens").longValue())
        assertFalse(request.has("max_tokens"))
        assertFalse(request.has("max_output_tokens"))
        assertFalse(request.has("stream_options"))
    }

    @Test fun `a capability probe can exceed a valid grant while the liveness request fits`() {
        val api = ChatApi.CHAT_COMPLETIONS
        profiles.preparePrepaid(body("""$messages,"max_tokens":16"""), api, headers, "A")
        val larger = body("""$messages,"max_tokens":64""")
        val refusal = assertThrows(RequestProfileRejection::class.java) { profiles.preparePrepaid(larger, api, headers, "A") }
        assertEquals(PREPAID_TEXT, refusal.profile)
        assertEquals(400, refusal.statusCode.value())
        val malformed = HttpHeaders().apply { set(PREPAID_MAX_OUTPUT_HEADER, "invalid") }
        val failure = assertThrows(ResponseStatusException::class.java) { profiles.preparePrepaid(larger, api, malformed, "A") }
        assertFalse(failure is RequestProfileRejection)
        assertEquals(500, failure.statusCode.value())
    }

    @Test fun `Gemini prepaid grants bind one inline text answer and cap the native generation config`() {
        val request = mapper.readValue("""{"contents":[{"parts":[{"text":"hi"}]}]}""", ObjectNode::class.java)
        profiles.preparePrepaid(request, ChatApi.GEMINI, headers, "A")
        assertEquals(32, request.at("/generationConfig/maxOutputTokens").intValue())
        for (config in listOf("""{"candidateCount":2}""", """{"responseModalities":["IMAGE"]}""", """{"maxOutputTokens":33}""", """{"max_output_tokens":500}""")) {
            request.set("generationConfig", mapper.readTree(config))
            assertThrows(ResponseStatusException::class.java) { profiles.preparePrepaid(request, ChatApi.GEMINI, headers, "A") }
        }
        request.remove("generationConfig")
        request.set("contents", mapper.readTree("""[{"parts":[{"fileData":{"fileUri":"gs://fixture/file"}}]}]"""))
        assertThrows(ResponseStatusException::class.java) { profiles.preparePrepaid(request, ChatApi.GEMINI, headers, "A") }
    }

    @Test fun `Gemini prepaid accepts bounded string labels without widening generation options`() {
        fun prepare(labels: String, extra: String = ""): ObjectNode {
            val request = mapper.readValue(
                """{"contents":[{"parts":[{"text":"hi"}]}],"labels":$labels$extra}""", ObjectNode::class.java)
            profiles.preparePrepaid(request, ChatApi.GEMINI, headers, "A")
            return request
        }
        val labels = """{"client":"antigravity-cli","request_id":"local-request"}"""
        val prepared = prepare(labels)
        assertEquals(mapper.readTree(labels), prepared.get("labels"))
        assertEquals(32, prepared.at("/generationConfig/maxOutputTokens").intValue())
        val bound = "a".repeat(63)
        val full = (1..63).associate { "tag_$it" to "" } + (bound to bound)
        assertEquals(64, prepare(mapper.writeValueAsString(full)).get("labels").size())
        for (invalid in listOf("null", "[]", """{"":"x"}""", """{"key":1}""", """{"key":{"text":"x"}}""",
                """{"${bound}x":"x"}""", """{"key":"${bound}x"}""", mapper.writeValueAsString(full + ("extra" to "x")))) {
            assertThrows(RequestProfileRejection::class.java) { prepare(invalid) }
        }
        for (extra in listOf(""","unknown":true""", ""","generationConfig":{"candidateCount":2}""",
                ""","generationConfig":{"maxOutputTokens":33}""")) {
            assertThrows(RequestProfileRejection::class.java) { prepare(labels, extra) }
        }
    }

    @Test fun `foreground Chat accepts only a single text reasoning alias in assistant history`() {
        fun prepare(history: String, api: ChatApi = ChatApi.CHAT_COMPLETIONS, foreground: Boolean = true,
                    options: String = ""): ObjectNode {
            val field = if (api == ChatApi.RESPONSES) "input" else "messages"
            val request = body(""" "$field":[{"role":"user","content":"first"},$history,{"role":"user","content":"next"}]$options""")
            profiles.preparePrepaid(request, api, headers, "A", foreground)
            return request
        }
        val history = """{"role":"assistant","content":"ok","reasoning":"previous"}"""
        val request = prepare(history)
        assertEquals(mapper.readTree(history), request.at("/messages/1"))
        assertEquals(32, request.path("max_tokens").intValue())
        val call = """{"role":"assistant","reasoning":"previous","content":null,"tool_calls":[{"id":"t","type":"function","function":{"name":"weather","arguments":"{}"}}]}"""
        val reply = """{"role":"tool","tool_call_id":"t","content":"rain"}"""
        assertEquals(mapper.readTree(call), prepare("$call,$reply").at("/messages/1"))
        for (role in listOf("user", "system", "developer", "tool"))
            assertThrows(RequestProfileRejection::class.java) { prepare(history.replace("assistant", role)) }
        for (value in listOf("null", "{}", "[]", "true", "12"))
            assertThrows(RequestProfileRejection::class.java) { prepare(history.replace("\"previous\"", value)) }
        for (field in listOf("reasoning_content", "other")) {
            val conflicting = """{"role":"assistant","content":"ok","reasoning":"text","$field":"other"}"""
            assertThrows(RequestProfileRejection::class.java) { prepare(conflicting) }
        }
        assertThrows(RequestProfileRejection::class.java) { prepare(history, ChatApi.MESSAGES) }
        assertThrows(RequestProfileRejection::class.java) { prepare(history, ChatApi.RESPONSES) }
        assertThrows(RequestProfileRejection::class.java) { prepare(history, foreground = false) }
        assertThrows(RequestProfileRejection::class.java) { prepare(history, options = ""","max_tokens":33""") }
    }

    @Test fun `a client function and its replayed result consume a single capped generation on every protocol`() {
        val invocations = mapOf(
            ChatApi.MESSAGES to """{"messages":[{"role":"user","content":"weather"},{"role":"assistant","content":[{"type":"tool_use","id":"t","name":"weather","input":{}}]},{"role":"user","content":[{"type":"tool_result","tool_use_id":"t","content":"rain"}]}],"tools":[{"name":"weather","input_schema":{"type":"object"}}],"tool_choice":{"type":"auto"}}""",
            ChatApi.CHAT_COMPLETIONS to """{"messages":[{"role":"assistant","content":null,"reasoning_content":"call","tool_calls":[{"id":"t","type":"function","function":{"name":"weather","arguments":"{}"}}]},{"role":"tool","tool_call_id":"t","content":"rain"}],"tools":[{"type":"function","function":{"name":"weather","parameters":{"type":"object"}}}],"parallel_tool_calls":true}""",
            ChatApi.RESPONSES to """{"input":[{"type":"message","id":"msg_1","status":"completed","role":"assistant","content":[{"type":"output_text","text":"Checking","annotations":[]}]},{"type":"function_call","id":"fc_1","status":"completed","call_id":"t","name":"weather","arguments":"{}"},{"type":"function_call_output","id":"fco_1","status":"completed","call_id":"t","output":"rain"}],"tools":[{"type":"function","name":"weather","parameters":{"type":"object"}}]}""",
            ChatApi.GEMINI to """{"contents":[{"role":"model","parts":[{"functionCall":{"name":"weather","args":{}},"thoughtSignature":"sig"}]},{"role":"user","parts":[{"functionResponse":{"name":"weather","response":{"result":"rain"}}}]}],"tools":[{"functionDeclarations":[{"name":"weather","parameters":{"type":"OBJECT"}}]}]}""",
        )
        for ((api, json) in invocations) {
            val request = mapper.readValue(json, ObjectNode::class.java)
            val tools = request.get("tools")
            profiles.preparePrepaid(request, api, headers, "A")
            val cap = if (api == ChatApi.GEMINI) request.at("/generationConfig/maxOutputTokens") else request.path(api.topLevelOutputLimit!!)
            assertEquals(32, cap.intValue(), api.name)
            assertEquals(tools, request.get("tools"))
        }
    }

    private fun route(nativeApi: ChatApi, provider: String, wireModel: String, profile: String,
                      compat: RuntimeCatalog.Compat? = null, published: String? = null,
                      policies: List<PrepaidChatPolicy> = TestProviders.prepaidPolicies): ChatRoute {
        val endpoint = UpstreamEndpoint("endpoint", provider, "catalog-alias", wireModel, URI("https://upstream.example"),
            "FIXTURE", OutboundHeaders.compile("endpoint", emptyMap(), emptyMap()), UpstreamProxy(), UpstreamAuth.BEARER, false,
            compat = compat)
        val fixture = FixtureChatClient(mapper)
        // Validation depends on each client's synchronous request hooks, not just its API enum.
        val offline = NativeChatExchange { _, _, _, _, _ -> error("Unexpected upstream call during validation") }
        val client = when (nativeApi) {
            ChatApi.CHAT_COMPLETIONS -> OpenAiChatClient(offline)
            ChatApi.RESPONSES -> OpenAiResponsesClient(offline)
            ChatApi.MESSAGES -> AnthropicMessagesClient(offline)
            ChatApi.GEMINI -> GeminiClient(offline)
            ChatApi.SYSTEM_ONE -> error("System One does not provide prepaid text generation")
        }
        val active = published?.let { profiles.withPublicModels(mapOf("public" to mapOf(nativeApi.profile to it))) } ?: profiles
        return ChatRoute(endpoint, client, fixture, active, profile, StandardChatWire, policies.policyFor(endpoint, profile))
    }

    @Test fun policyMatchingRunsOnlyAtBindingAndNativeOptionsStayIndependent() {
        val api = ChatApi.RESPONSES
        val hints = """"input":"hi","reasoning":{"effort":"low"}"""
        val search = """"input":"hi","tools":[{"type":"web_search"}]"""
        val conversion = ConversationConversion(ChatApi.CHAT_COMPLETIONS, api.profile, mapper, 32L, null)
        for (allowHints in listOf(true, false)) {
            var matchCalls = 0
            val policy = object : PrepaidChatPolicy {
                override fun matches(endpoint: UpstreamEndpoint, profile: String?): Boolean {
                    matchCalls++
                    return true
                }
                override fun supportsNativeClientHints(endpoint: UpstreamEndpoint) = allowHints
                override fun supportsMeteredSearch(endpoint: UpstreamEndpoint) = !allowHints
            }
            val native = route(api, "test", "wire", api.profile, policies = listOf(policy))
            assertEquals(1, matchCalls)
            val allowed = if (allowHints) hints else search
            repeat(2) { native.validate(body(allowed), "public", headers = headers) }
            assertThrows(RequestProfileRejection::class.java) {
                native.validate(body(if (allowHints) search else hints), "public", headers = headers)
            }
            val converted = native.withConversion(conversion)
            assertThrows(RequestProfileRejection::class.java) { converted.validate(body(allowed), "public", headers = headers) }
            assertEquals(1, matchCalls)
        }
    }

    @Test fun overlappingProviderAndProfileKeepWirePrecedenceAndMandatoryCapsInEitherOrder() {
        val chat = ChatApi.CHAT_COMPLETIONS
        val flash = route(chat, "bailian-beijing", "qwen3.8-flash", chat.profile).endpoint
        val mixed = route(chat, "bailian-beijing", "deepseek-flash", chat.profile).endpoint
        val kimi = route(chat, "kimi-official", "kimi-k3", chat.profile).endpoint
        for (policies in listOf(TestProviders.prepaidPolicies, TestProviders.prepaidPolicies.reversed())) {
            val plain = body("""$messages,"max_tokens":31""")
            policies.policyFor(flash, "deepseek-chat").prepaidReasoningLimit(plain, chat)!!.applyTo(plain)
            assertEquals(31, plain.path("max_completion_tokens").intValue())
            assertFalse(plain.has("max_tokens"))
            val failure = assertThrows(RequestProfileRejection::class.java) {
                policies.policyFor(mixed, "deepseek-chat").prepaidReasoningLimit(plain, chat)
            }
            assertTrue(failure.reason!!.contains("Bailian Chat model"))
            val thinking = body("""$messages,"max_completion_tokens":17,"thinking":{"type":"disabled"}""")
            policies.policyFor(kimi, "deepseek-chat").prepaidReasoningLimit(thinking, chat)!!.applyTo(thinking)
            assertEquals(17, thinking.path("max_tokens").intValue())
            assertFalse(thinking.has("max_completion_tokens"))
            val effort = body("""$messages,"max_completion_tokens":13,"reasoning_effort":"low"""")
            policies.policyFor(kimi, chat.profile).prepaidReasoningLimit(effort, chat)!!.applyTo(effort)
            assertEquals(13, effort.path("max_tokens").intValue())
            assertFalse(effort.has("max_completion_tokens"))
        }
    }

    @Test fun duplicateMatchingPoliciesAndSchemaFormatsFailBeforeServingTraffic() {
        val chat = ChatApi.CHAT_COMPLETIONS
        val policies = TestProviders.prepaidPolicies
        assertThrows(IllegalArgumentException::class.java) {
            route(chat, "bailian-beijing", "qwen3.8-flash", chat.profile, policies = policies + policies)
        }
        val providers = TestProviders.formatProviders
        assertThrows(IllegalArgumentException::class.java) { requestFormats(providers + providers) }
        val shadow = object : RequestFormatProvider {
            override val formats = listOf(RequestFormat("image-source") { true })
        }
        assertThrows(IllegalArgumentException::class.java) { requestFormats(providers + shadow) }
    }

    @Test fun explicitRewritesPrecedeDeepSeekPublicationButStrippingDoesNot() {
        val compat = RuntimeCatalog.Compat(listOf("stream_options"), listOf("role: developer -> system", "response_format"), false)
        val chat = route(ChatApi.CHAT_COMPLETIONS, "deepseek-official", "deepseek-flash", "deepseek-chat", compat, "deepseek-chat")
        val role = """"messages":[{"role":"developer","content":"brief"},{"role":"user","content":"hi"}]"""
        val schema = """"response_format":{"type":"json_schema","json_schema":{"name":"demo","schema":{"type":"object"}}}"""
        for (grant in listOf(null, headers)) {
            val payload = body("""$role,$schema""")
            chat.validate(payload, "public", headers = grant)
            assertEquals("json_object", payload.at("/response_format/type").asString())
            assertFalse(payload.at("/response_format").has("json_schema"))
            assertTrue(payload.at("/messages/0/content").asString().contains("""{"type":"object"}"""))
            assertEquals("system", payload.at("/messages/1/role").asString())
            assertEquals("brief", payload.at("/messages/1/content").asString())
            for (raw in listOf(role, """$messages,$schema""")) {
                val error = assertThrows(RequestProfileRejection::class.java) {
                    chat.validate(body(raw), "public", applyCompat = false, headers = grant)
                }
                assertEquals("deepseek-chat", error.profile)
                assertEquals(400, error.statusCode.value())
            }
        }
        for (field in listOf(""""top_p":0""", """"stream_options":{"include_usage":true}""",
                """"tool_choice":"required"""", """"n":2""", """"response_format":{"type":"json_schema","json_schema":{"name":"missing"}}""")) {
            assertThrows(RequestProfileRejection::class.java) { chat.validate(body("""$role,$field"""), "public", headers = headers) }
        }
    }

    @Test fun prepaidNativeImageProbesKeepTheirPayloadAndBatchRemainsTextOnly() {
        for ((api, field) in listOf(ChatApi.CHAT_COMPLETIONS to "image_url", ChatApi.RESPONSES to "input_image",
            ChatApi.MESSAGES to "image.source", ChatApi.GEMINI to "inlineData.image")) {
            val image = diagnosticBody(mapper, api, "What color?", 16, setOf(field))
            val expected = image.deepCopy()
            profiles.preparePrepaid(image, api, headers, "A", foreground = true)
            assertEquals(expected, image, field)
            if (api == ChatApi.CHAT_COMPLETIONS) {
                val chat = route(api, "kimi", "kimi-k3", "openai-chat")
                assertNull(BatchEndpoint(chat, 32).boundOutput(image))
            }
        }
        fun reject(api: ChatApi, data: String) {
            assertThrows(RequestProfileRejection::class.java) { profiles.preparePrepaid(body(data), api, headers, "A", foreground = true) }
        }
        for (part in listOf("""{"type":"image_url","image_url":{"url":"file:///local"}}""",
            """{"type":"image_url","image_url":{"url":"data:video/mp4;base64,AA=="}}""",
            """{"type":"input_image","image_url":"https://example.org/a.png"}""",
            """{"type":"image_url","image_url":{"url":"https://example.org/a.png","file_id":"f"}}""")) {
            reject(ChatApi.CHAT_COMPLETIONS, """"messages":[{"role":"user","content":[$part]}]""")
        }
        reject(ChatApi.RESPONSES, """"input":[{"role":"user","content":[{"type":"input_image","file_id":"f"}]}]""")
        reject(ChatApi.MESSAGES, """"messages":[{"role":"user","content":[{"type":"image","source":{"type":"base64","data":"AA==","media_type":"audio/wav"}}]}]""")
        val audio = diagnosticBody(mapper, ChatApi.GEMINI, "What color?", 16, setOf("inlineData.image"))
        (audio.at("/contents/0/parts/1/inlineData") as ObjectNode).put("mimeType", "audio/wav")
        assertThrows(RequestProfileRejection::class.java) { profiles.preparePrepaid(audio, ChatApi.GEMINI, headers, "A", foreground = true) }
    }

    @Test fun `DeepSeek disabled thinking allows a named client tool with the native output ceiling`() {
        val chat = route(ChatApi.CHAT_COMPLETIONS, "deepseek-official", "deepseek-flash", "deepseek-chat")
        val tool = """"tools":[{"type":"function","function":{"name":"ping","parameters":{"type":"object"}}}],
            "tool_choice":{"type":"function","function":{"name":"ping"}}"""
        val request = body("""$messages,$tool,"thinking":{"type":"disabled"},"max_completion_tokens":16""")
        chat.validate(request, "public", headers = headers)
        assertEquals(16, request.path("max_tokens").intValue())
        assertFalse(request.has("max_completion_tokens"))
        assertEquals("ping", request.at("/tool_choice/function/name").asString())
        for (bad in listOf(tool, """$tool,"thinking":{"type":"enabled"}""",
                """"response_format":{"type":"json_schema","json_schema":{"name":"demo","schema":{"type":"object"}}}""")) {
            val rejection = assertThrows(ResponseStatusException::class.java) {
                chat.validate(body("""$messages,$bad"""), null, headers = headers)
            }
            assertEquals(400, rejection.statusCode.value())
        }
    }

    @Test fun `Chat output schemas pass intact and Bailian effort retains a combined ceiling through endpoint rewrites`() {
        val compat = RuntimeCatalog.Compat(emptyList(), listOf("max_completion_tokens -> max_tokens"), false)
        val chat = route(ChatApi.CHAT_COMPLETIONS, "bailian-beijing", "qwen3.8-flash", "bailian-chat", compat)
        val format = """{"type":"json_schema","json_schema":{"name":"demo","strict":true,"schema":{"type":"object","properties":{}}}}"""
        for (reason in listOf(""""reasoning_effort":"low"""", """"enable_thinking":true""")) {
            val request = body("""$messages,"response_format":$format,$reason,"max_completion_tokens":15""")
            chat.validate(request, "public", headers = headers)
            assertEquals(mapper.readTree(format), request.path("response_format"))
            assertEquals(15, request.path("max_completion_tokens").intValue())
            assertFalse(request.has("max_tokens"))
        }
        val onlySchema = body("""$messages,"response_format":$format""")
        chat.validate(onlySchema, "public", headers = headers)
        assertEquals(32, onlySchema.path("max_completion_tokens").intValue())
        val generic = route(ChatApi.CHAT_COMPLETIONS, "generic", "wire", "openai-chat")
        val json = body("""$messages,"response_format":{"type":"json_object"}""")
        generic.validate(json, "public", headers = headers)
        assertEquals("json_object", json.at("/response_format/type").asString())
        assertEquals(32, json.path("max_tokens").intValue())
        val strip = RuntimeCatalog.Compat(listOf("max_completion_tokens"), emptyList(), false)
        for (incompatible in listOf(compat, strip)) {
            val rewritten = route(ChatApi.CHAT_COMPLETIONS, "generic", "wire", "openai-chat", incompatible)
            val failure = assertThrows(ResponseStatusException::class.java) {
                rewritten.validate(body("""$messages,"reasoning_effort":"high""""), "public", headers = headers)
            }
            assertEquals(400, failure.statusCode.value())
            rewritten.validate(body(messages), "public", headers = headers)
        }
    }

    @Test fun `a hybrid model may use an answer-only ceiling only if the outgoing request keeps thinking off`() {
        fun legacy(compat: RuntimeCatalog.Compat? = null) =
            route(ChatApi.CHAT_COMPLETIONS, "bailian-beijing", "qwen4-35b-a3b", "bailian-chat", compat)
        fun disabled() = body("""$messages,"enable_thinking":false,"max_completion_tokens":11""")
        val request = disabled()
        legacy().validate(request, "public", headers = headers)
        assertEquals(false, request.path("enable_thinking").booleanValue())
        assertEquals(11, request.path("max_tokens").intValue())
        val strip = RuntimeCatalog.Compat(listOf("enable_thinking"), emptyList(), false)
        assertEquals(400, assertThrows(ResponseStatusException::class.java) {
            legacy(strip).validate(disabled(), "public", headers = headers)
        }.statusCode.value())
        assertEquals(400, assertThrows(ResponseStatusException::class.java) {
            legacy().validate(body("""$messages,"enable_thinking":true"""), "qwen3.8-flash", headers = headers)
        }.statusCode.value())
    }

    @Test fun `Responses Gemini and Kimi Batch keep their original funding contracts`() {
        val responses = route(ChatApi.RESPONSES, "generic", "wire", "openai-responses")
        responses.validate(body(""""input":"hi""""), "public", headers = headers)
        for (fields in listOf(""""thinking":{"type":"enabled"}""", """"reasoning_effort":"high"""", """"max_tokens":32""")) {
            assertEquals(400, assertThrows(ResponseStatusException::class.java) {
                responses.validate(body(""""input":"hi",$fields"""), "public", headers = headers)
            }.statusCode.value())
        }
        val gemini = route(ChatApi.GEMINI, "google", "wire", "google-gemini")
        val geminiRequest = mapper.readValue("""{"contents":[{"parts":[{"text":"hi"}]}],"reasoning_effort":"high"}""", ObjectNode::class.java)
        assertEquals(400, assertThrows(ResponseStatusException::class.java) {
            gemini.validate(geminiRequest, "public", headers = headers)
        }.statusCode.value())
        val chat = route(ChatApi.CHAT_COMPLETIONS, "kimi-official", "kimi", "openai-chat")
        val adapter = TestProviders.batch.single { it.usageFormat == "kimi-chat" }.forProvider(chat.endpoint.providerId)
        val kimi = BatchEndpoint(chat, 32, adapter)
        assertEquals(32L, kimi.boundOutput(body("""$messages,"reasoning_effort":"high"""")))
        for (option in listOf(""""response_format":{"type":"json_object"}""", """"enable_thinking":true""", """"thinking":{"type":"enabled"}""")) {
            assertNull(kimi.boundOutput(body("""$messages,$option""")))
        }
    }

    @Test fun flashWireUsesOneAuthorizedTotal() {
        val chat = ChatApi.CHAT_COMPLETIONS
        val rewrite = RuntimeCatalog.Compat(emptyList(), listOf("max_completion_tokens -> max_tokens"), false)
        for ((provider, model, maximum) in listOf(Triple("bailian-beijing", "qwen3.8-flash", 131072),
                Triple("bailian-beijing", "deepseek-v4.1-flash", 393216),
                Triple("deepseek-official", "deepseek-flash", 393216))) {
            val bailian = provider == "bailian-beijing"
            val target = route(chat, provider, model, if (bailian) "bailian-chat" else "deepseek-chat", rewrite)
            val native = if (bailian) "max_completion_tokens" else "max_tokens"
            val other = if (bailian) "max_tokens" else "max_completion_tokens"
            for (field in listOf(null, "max_tokens", "max_completion_tokens")) {
                val cap = if (field != null) 32000 else if (model == "qwen3.8-flash") 16384 else 8192
                val request = body(if (field == null) messages else """$messages,"$field":32000""")
                headers.set(PREPAID_MAX_OUTPUT_HEADER, cap.toString())
                target.validate(request, "alias", headers = headers)
                assertEquals(cap, request.path(native).intValue())
                assertFalse(request.has(other))
            }
            headers.set(PREPAID_MAX_OUTPUT_HEADER, maximum.toString())
            assertEquals(400, assertThrows(ResponseStatusException::class.java) {
                target.validate(body("""$messages,"max_tokens":${maximum + 1}"""), "alias", headers = headers)
            }.statusCode.value())
        }
    }

    @Test fun claudeCodeHintsStayIntactOnlyOnNativeQwenFlash() {
        val api = ChatApi.MESSAGES
        val target = route(api, "bailian-beijing", "qwen3.8-flash", "bailian-messages")
        val fields = """"messages":[{"role":"user","content":[{"type":"text","text":"hi","cache_control":{"type":"ephemeral"}}]}],
            "system":[{"type":"text","text":"answer briefly"}],"metadata":{"user_id":"demo"},"stream":true,"tools":[],
            "thinking":{"type":"adaptive","display":"omitted"},"output_config":{"effort":"high"},"max_tokens":32000,
            "context_management":{"edits":[{"type":"clear_thinking_20251015","keep":"all"}]}"""
        headers.set(PREPAID_MAX_OUTPUT_HEADER, "32000")
        headers.set("anthropic-version", "2023-06-01")
        headers.add("anthropic-beta", "claude-code-20250219, context-management-2025-06-27")
        headers.add("anthropic-beta", "interleaved-thinking-2025-05-14")
        val request = body(fields)
        target.validate(request, "public", headers = headers)
        assertEquals(body(fields), request)
        fun denied(data: String, service: ChatRoute = target) {
            assertEquals(400, assertThrows(ResponseStatusException::class.java) {
                service.validate(body(data), "public", headers = headers)
            }.statusCode.value())
        }
        denied(fields.replace("clear_thinking_20251015", "compact_server_side"))
        denied("""$fields,"unknown":true""")
        headers.add("anthropic-beta", "unknown-beta")
        denied(fields)
        headers.remove("anthropic-beta")
        denied(fields, route(api, "generic", "qwen3.8-flash", "anthropic-messages"))
        headers.set("anthropic-version", "future")
        denied(fields)
    }

    @Test fun claudeCodeBareBetasKeepTheCapAndReportOnlyRejectedIdentifiers() {
        val api = ChatApi.MESSAGES
        val target = route(api, "bailian-beijing", "qwen3.8-flash", "bailian-messages")
        headers.set(PREPAID_MAX_OUTPUT_HEADER, "256")
        headers.set("anthropic-version", "2023-06-01")
        val betas = "claude-code-20250219,interleaved-thinking-2025-05-14,mid-conversation-system-2026-04-07,effort-2025-11-24"
        headers.set("anthropic-beta", betas)
        val fields = """$messages,"max_tokens":256,"output_config":{"effort":"high"},"metadata":{"user_id":"demo"},
            "system":[{"type":"text","text":"brief","cache_control":{"type":"ephemeral"}}],"tools":[],"stream":true"""
        val request = body(fields)
        target.validate(request, "public", headers = headers)
        assertEquals(body(fields), request)
        fun rejected(data: String = fields, service: ChatRoute = target): String {
            val failure = assertThrows(RequestProfileRejection::class.java) {
                service.validate(body(data), "public", headers = headers)
            }
            assertEquals(400, failure.statusCode.value())
            return failure.reason.orEmpty()
        }
        rejected(fields.replace("256", "257"))
        rejected(fields.replace("\"high\"", "\"high\",\"extra\":true"))
        rejected(messages, route(api, "generic", "qwen3.8-flash", "anthropic-messages"))
        headers.add("anthropic-beta", "mcp-client-2025-04-04, code-execution-2025-05-22")
        headers.add("anthropic-beta", "mcp-client-2025-04-04,web-fetch-2025-09-10,compact-2026-01-12")
        val detail = rejected()
        assertEquals("mcp-client-2025-04-04, code-execution-2025-05-22, web-fetch-2025-09-10, compact-2026-01-12",
            detail.substringAfter(": "))
        headers.set("anthropic-beta", "bad\r\nfeature\u0000, " + "x".repeat(1024) + ", y, z, hidden")
        assertEquals("badfeature, " + "x".repeat(64) + ", y, z", rejected().substringAfter(": "))
        headers.set("anthropic-beta", "effort-\u00002025-11-24")
        rejected()
    }

    @Test fun codexEffortStaysWithinNativeQwenResponsesAndThePrepaidGrant() {
        val api = ChatApi.RESPONSES
        val target = route(api, "bailian-beijing", "qwen3.8-flash", "bailian-responses")
        fun input(options: String) = body(""""input":"hi","reasoning":{$options}""")
        for (effort in listOf("none", "minimal", "low", "medium", "high", "xhigh", "max")) {
            val options = """"summary":"auto","effort":"$effort""""
            val request = input(options)
            target.validate(request, "public", headers = headers)
            assertEquals(input(options).put("store", false).put("max_output_tokens", 32L), request)
        }
        val low = """"effort":"low""""
        val smaller = input(low).put("max_output_tokens", 16)
        target.validate(smaller, "public", headers = headers)
        assertEquals(16, smaller.path("max_output_tokens").intValue())
        fun denied(request: ObjectNode, service: ChatRoute = target) {
            assertEquals(400, assertThrows(RequestProfileRejection::class.java) {
                service.validate(request, "public", headers = headers)
            }.statusCode.value())
        }
        denied(input(""""effort":"unlimited""""))
        denied(input(""""effort":null"""))
        denied(input("""$low,"budget":1"""))
        denied(input(low).put("max_output_tokens", 33))
        denied(input(low), route(api, "generic", "qwen3.8-flash", "openai-responses"))
    }

    @Test fun codexLocalToolsAndBillableSearchStaySeparate() {
        val api = ChatApi.RESPONSES
        val target = route(api, "bailian.test", "qwen3.8-flash", "bailian-responses")
        val function = """{"type":"function","name":"ping","parameters":{"type":"object"},"strict":false}"""
        val namespace = """{"type":"namespace","name":"local","description":"demo","tools":[$function]}"""
        val fields = """"input":[{"id":"item","type":"message","role":"developer","content":[{"type":"input_text","text":"hi"}]},
                {"type":"function_call","name":"ping","namespace":"local","arguments":"{}","call_id":"c"},
                {"type":"function_call_output","output":"done","call_id":"c"}],
            "client_metadata":{"thread_id":"example","x-codex-turn-metadata":"{}"},"prompt_cache_key":"demo",
            "include":["reasoning.encrypted_content"],"reasoning":{"summary":"auto"},
            "stream":true,"store":false,"parallel_tool_calls":true,"tool_choice":"auto""""
        val local = """$fields,"tools":[$function,$namespace]"""
        val request = body(local)
        headers.set(PREPAID_MAX_OUTPUT_HEADER, "16384")
        target.validate(request, "public", headers = headers)
        assertEquals(body(local).put("max_output_tokens", 16384L), request)
        fun denied(data: String, service: ChatRoute = target) = assertThrows(RequestProfileRejection::class.java) {
            service.validate(body(data), "public", headers = headers)
        }
        val search = """{"type":"web_search","external_web_access":false}"""
        val withSearch = """$fields,"tools":[$function,$search,$namespace]"""
        val enabled = body(withSearch)
        target.validate(enabled, "public", headers = headers)
        assertEquals(body(withSearch).put("max_output_tokens", 16384L), enabled)
        denied(withSearch.replace(search, "$search,$search"))
        denied(withSearch.replace("external_web_access", "unknown_extension"))
        denied(withSearch.replace("web_search", "web_search_preview"))
        denied(""""input":"hi","tools":[$search]""", route(api, "generic", "qwen3.8-flash", "openai-responses"))
        denied(local.replace(namespace, namespace.replace(function, search)))
        denied(local.replace("reasoning.encrypted_content", "web_search_call.results"))
        denied(local.replace(""""summary":"auto"""", """"summary":"auto","budget":1"""))
        denied(local, route(api, "generic", "qwen3.8-flash", "openai-responses"))
        denied(""""input":"hi","tools":[$namespace]""", route(api, "bailian-beijing", "qwen-plus", "bailian-responses"))
    }

    @Test fun `thinking budgets must fit the actual cap and the supplier contract`() {
        val grant = HttpHeaders().apply { set(PREPAID_MAX_OUTPUT_HEADER, "4096") }
        val anthropic = route(ChatApi.MESSAGES, "claude", "native", "anthropic-messages")
        val bailian = route(ChatApi.MESSAGES, "bailian-beijing", "qwen3.8-flash", "bailian-messages")
        val split = route(ChatApi.MESSAGES, "bailian-beijing", "glm-5.2", "bailian-messages")
        val limited = """"max_tokens":2048,"thinking":{"type":"enabled","budget_tokens":1024}"""
        for (endpoint in listOf(anthropic, bailian)) {
            val request = body("""$messages,$limited""")
            endpoint.validate(request, "public", headers = grant)
            assertEquals(2048, request.path("max_tokens").intValue())
        }
        anthropic.validate(body("""$messages,"thinking":{"type":"adaptive","display":"omitted"}"""), "public", headers = grant)
        split.validate(body("""$messages,"thinking":{"type":"disabled"}"""), "public", headers = grant)
        val deepseek = route(ChatApi.MESSAGES, "deepseek-official", "deepseek-flash", "anthropic-messages")
        deepseek.validate(body("""$messages,"thinking":{"type":"disabled"}"""), "public", headers = grant)
        val alwaysThinking = route(ChatApi.MESSAGES, "bailian-beijing", "kimi-k2.7-code", "bailian-messages")
        for ((endpoint, options) in listOf(split to limited, deepseek to limited, alwaysThinking to """"thinking":{"type":"disabled"}""",
                anthropic to """"max_tokens":1024,"thinking":{"type":"enabled","budget_tokens":1024}""",
                anthropic to """"thinking":{"type":"enabled","budget_tokens":1023}""",
                anthropic to """"thinking":{"type":"enabled"}""", split to """"thinking":{"type":"adaptive"}""",
                anthropic to """"thinking":{"type":"enabled","budget_tokens":9223372036854775808}""")) {
            val failure = assertThrows(ResponseStatusException::class.java) { endpoint.validate(body("""$messages,$options"""), "public", headers = grant) }
            assertEquals(400, failure.statusCode.value(), options)
        }
    }

    @Test fun `only prepaid calls reject extra generations external references and unknown extensions`() {
        val cases = listOf(
            ChatApi.CHAT_COMPLETIONS to """$messages,"n":8""",
            ChatApi.CHAT_COMPLETIONS to """$messages,"best_of":4""",
            ChatApi.CHAT_COMPLETIONS to """$messages,"store":true""",
            ChatApi.CHAT_COMPLETIONS to """$messages,"tools":[{"type":"deepseek_web_search"}]""",
            ChatApi.CHAT_COMPLETIONS to """$messages,"response_format":{"type":"json_schema","json_schema":{"name":"missing"}}""",
            ChatApi.CHAT_COMPLETIONS to """$messages,"thinking":{"type":"enabled","tools":[{"type":"web_search"}]}""",
            ChatApi.CHAT_COMPLETIONS to """$messages,"reasoning_effort":"unlimited"""",
            ChatApi.CHAT_COMPLETIONS to """$messages,"reasoning_effort":"high","thinking_budget":8000""",
            ChatApi.RESPONSES to """"input":"text","background":true""",
            ChatApi.RESPONSES to """"input":"text","tools":[{"type":"code_interpreter","container":{"type":"auto"}}]""",
            ChatApi.RESPONSES to """"input":"text","response_format":{"type":"json_object"}""",
            ChatApi.MESSAGES to """$messages,"reasoning_effort":"high"""",
            ChatApi.CHAT_COMPLETIONS to """$messages,"unknown_provider_option":1""",
            ChatApi.CHAT_COMPLETIONS to """$messages,"max_tokens":33""",
            ChatApi.MESSAGES to """$messages,"max_tokens":0""",
            ChatApi.CHAT_COMPLETIONS to """$messages,"max_tokens":1,"max_completion_tokens":2""",
            ChatApi.MESSAGES to """"messages":[{"role":"user","content":[{"type":"image","source":{"url":"example"}}]}]""",
            ChatApi.RESPONSES to """"input":[{"type":"item_reference","id":"id"}]""",
            ChatApi.RESPONSES to """"input":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"hi","annotations":[{"type":"file_citation","file_id":"id"}]}]}]""",
            ChatApi.RESPONSES to """"input":"text","previous_response_id":"id"""",
            ChatApi.RESPONSES to """"input":"text","tools":[{"type":"web_search"}]""",
            ChatApi.MESSAGES to """$messages,"tools":[{"type":"web_search_20250305","name":"web_search","input_schema":{}}]""",
            ChatApi.GEMINI to """"contents":[{"parts":[{"text":"hello"}]}],"tools":[{"googleSearch":{}}]""",
        )
        for ((api, data) in cases) {
            val request = body(data)
            if (api == ChatApi.GEMINI) request.remove("model")
            val rejected = assertThrows(ResponseStatusException::class.java) { profiles.preparePrepaid(request, api, headers, "A", foreground = true) }
            assertEquals(400, rejected.statusCode.value(), data)
            profiles.preparePrepaid(request, api, HttpHeaders(), "A")
        }
        headers.set("anthropic-beta", "extended-context")
        assertThrows(ResponseStatusException::class.java) {
            profiles.preparePrepaid(body(messages), ChatApi.MESSAGES, headers, "A")
        }
    }
}
