package org.zooway.protocol.llm.validation

import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.RewriteRules.Body
import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.common.catalog.rewrite.AttemptRewrite
import org.zooway.common.catalog.rewrite.BodyRewrites
import org.zooway.common.catalog.rewrite.RewriteValues
import org.zooway.common.delegation.ALLOW_CONVERSION_HEADER
import org.zooway.common.delegation.PREPAID_MAX_OUTPUT_HEADER
import org.zooway.common.observability.AttemptRef
import org.zooway.protocol.TestProviders
import org.zooway.protocol.catalog.UpstreamAuth
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.llm.conversion.ConversationConversion
import org.zooway.protocol.llm.dialect.AnthropicMessagesClient
import org.zooway.protocol.llm.dialect.GeminiClient
import org.zooway.protocol.llm.dialect.OpenAiChatClient
import org.zooway.protocol.llm.dialect.OpenAiResponsesClient
import org.zooway.protocol.llm.transport.NativeChatExchange
import org.zooway.protocol.llm.transport.PrepaidRequestRejected
import org.zooway.protocol.transport.OutboundHeaders
import org.zooway.protocol.transport.UpstreamProxy
import java.net.URI
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

internal class BodyRewriteValidationTest {
    private val mapper = JsonMapper.builder().build()
    private val names = ChatApi.entries.map { it.profile } + "kimi-chat"
    private val profiles = RequestProfiles(names.associateWith { "classpath:/validation/$it.json" },
        emptyMap(), mapper, TestProviders.formatProviders)
    private val chat = ChatApi.CHAT_COMPLETIONS
    private val messages = """"messages":[{"role":"user","content":"hello"}]"""
    private val grant = HttpHeaders().apply {
        set(PREPAID_MAX_OUTPUT_HEADER, "2048")
        set(ALLOW_CONVERSION_HEADER, "true")
    }

    private fun input(content: String = messages) = mapper.readValue("""{"model":"public",$content}""", ObjectNode::class.java)
    private fun rule(path: String, value: String, op: String = "set") = Body(op, path, mapper.readTree(value), null, null)
    private fun attempt(api: ChatApi, vararg fields: Body) = AttemptRewrite(BodyRewrites.compile(api, fields.toList()),
        null, RewriteValues(AttemptRef("request", "attempt"), "public"), 4096)

    private fun validator(api: ChatApi, inbound: ChatApi? = null, provider: String = "custom", model: String = "actual",
                          profile: String? = null, compat: RuntimeCatalog.Compat? = null): ChatRequestValidator {
        val endpoint = UpstreamEndpoint("endpoint", provider, model, null, URI("https://upstream.example"),
            "FIXTURE", OutboundHeaders.compile("endpoint", emptyMap(), emptyMap()), UpstreamProxy(), UpstreamAuth.BEARER,
            null, compat = compat)
        val offline = NativeChatExchange { _, _, _, _, _ -> error("Validation must finish before dispatch") }
        val client = when (api) {
            ChatApi.CHAT_COMPLETIONS -> OpenAiChatClient(offline)
            ChatApi.RESPONSES -> OpenAiResponsesClient(offline)
            ChatApi.MESSAGES -> AnthropicMessagesClient(offline)
            ChatApi.GEMINI -> GeminiClient(offline)
            ChatApi.SYSTEM_ONE -> error("Not a rewrite protocol")
        }
        val conversion = inbound?.let { ConversationConversion(it, api.profile, mapper, 4096, null) }
        return ChatRequestValidator(endpoint, client, profiles, profile, TestProviders.prepaidPolicies.policyFor(endpoint, profile), conversion)
    }

    @Test fun conversionAppliesOnlyToTheOutgoingProtocolAndLeavesTheInboundRequestAlone() {
        val caps = mapOf(chat to "max_tokens", ChatApi.RESPONSES to "max_output_tokens",
            ChatApi.MESSAGES to "max_tokens", ChatApi.GEMINI to "generationConfig.maxOutputTokens")
        for ((api, path) in caps) {
            val inbound = if (api == chat) ChatApi.RESPONSES else chat
            val source = if (inbound == chat) input("""$messages,"max_tokens":128""") else input(""""input":"hi","max_output_tokens":128,"store":false""")
            val original = source.deepCopy()
            val sample = if (api == ChatApi.GEMINI) "generationConfig.temperature" else "temperature"
            val rewrite = attempt(api, rule(path, "64", "capOutput"), rule(sample, "0.5"),
                Body("set", "metadata.trace", null, "req_\${attempt_id}", null), rule("vendor.extra", "1"))
            val result = validator(api, inbound).prepare(source, "public", true, grant, null, rewrite)
            assertEquals(64, result.at("/" + path.replace('.', '/')).intValue(), api.profile)
            assertEquals(0.5, result.at("/" + sample.replace('.', '/')).doubleValue(), api.profile)
            assertEquals("req_attempt", result.at("/metadata/trace").asString())
            assertEquals(1, result.at("/vendor/extra").intValue())
            assertEquals(original, source)
            if (api == ChatApi.RESPONSES) assertFalse(result.get("store").booleanValue())
            if (api == ChatApi.GEMINI) assertFalse(result.has("model"))
        }
    }

    @Test fun onlyExplicitStrippingMayRemoveClientExtensionsBeforeTheStrictPrepaidCheck() {
        val validator = validator(chat)
        val cap = attempt(chat, rule("max_tokens", "16", "capOutput"))
        assertThrows(PrepaidRequestRejected::class.java) {
            validator.prepare(input("""$messages,"max_tokens":2049"""), "public", true, grant, null, cap)
        }
        val extension = attempt(chat, Body("delete", "unsupported", null, null, null),
            rule("vendor.extra", "0"), rule("private_default", "\"server\"", "default"))
        val valid = validator.prepare(input("""$messages,"unsupported":"strip me""""), "public", true, grant, null, extension)
        assertFalse(valid.has("unsupported"))
        assertTrue(valid.at("/vendor/extra").isIntegralNumber)
        assertEquals("server", valid.path("private_default").asString())
        assertEquals(2048L, valid.get("max_tokens").longValue())
        for (untrusted in listOf(""""vendor":{"extra":1}""", """"private_default":"client"""", """"other":true""")) {
            assertThrows(PrepaidRequestRejected::class.java) {
                validator.prepare(input("""$messages,$untrusted"""), "public", true, grant, null, extension)
            }
        }
        val converted = validator(ChatApi.RESPONSES, inbound = chat)
        assertThrows(PrepaidRequestRejected::class.java) {
            // A destination rule cannot erase a field in the unrelated source protocol.
            converted.prepare(input("""$messages,"unsupported":1"""), "public", true, grant, null,
                attempt(ChatApi.RESPONSES, Body("delete", "unsupported", null, null, null)))
        }
    }

    @Test fun suppressingThinkingDoesNotWaiveTheBudgetForOtherReasoningOrCallerFields() {
        val generic = validator(chat)
        val disable = attempt(chat, rule("enable_thinking", "false"))
        val valid = generic.prepare(input("""$messages,"reasoning_effort":"high""""), "public", true, grant, null, disable)
        assertFalse(valid.get("enable_thinking").booleanValue())
        assertEquals(2048L, valid.get("max_completion_tokens").longValue())
        assertThrows(PrepaidRequestRejected::class.java) {
            generic.prepare(input("""$messages,"enable_thinking":true"""), "public", true, grant, null, disable)
        }
        assertThrows(PrepaidRequestRejected::class.java) {
            generic.prepare(input(), "public", true, grant, null, attempt(chat, rule("enable_thinking", "true")))
        }
    }

    @Test fun prepaidWireGuardKeepsTheExactGrantSingleGenerationAndGeminiLabelConstraints() {
        for (invalid in listOf("1.2", "\"1\"", "2", "null")) {
            assertThrows(RequestProfileRejection::class.java) {
                profiles.verifyRewrittenOutput(input(""""max_tokens":1,"n":$invalid"""), chat, grant)
            }
        }
        for (invalid in listOf("2049", "null", "0", "1.1")) {
            assertThrows(RequestProfileRejection::class.java) {
                profiles.verifyRewrittenOutput(input(""""max_tokens":$invalid"""), chat, grant)
            }
        }
        val api = ChatApi.GEMINI
        val validator = validator(api)
        fun generate(label: String): ObjectNode {
            val source = mapper.readValue("""{"contents":[{"parts":[{"text":"hello"}]}]}""", ObjectNode::class.java)
            return validator.prepare(source, "public", true, grant, null,
                attempt(api, rule("labels.tag", label), rule("vendor.extra", "1")))
        }
        val label = "x".repeat(63)
        assertEquals(label, generate("\"$label\"").at("/labels/tag").asString())
        for (invalid in listOf("\"${label}x\"", "1", "false"))
            assertThrows(PrepaidRequestRejected::class.java) { generate(invalid) }
    }

    @Test fun originalAndRewrittenSamplingParametersMustMeetTheNativeAndSupplierProfiles() {
        val valid = attempt(chat, rule("temperature", "0.5"))
        val invalid = attempt(chat, rule("temperature", "3"))
        val generic = validator(chat)
        assertThrows(RequestProfileRejection::class.java) {
            generic.prepare(input("""$messages,"temperature":3"""), "public", true, HttpHeaders.EMPTY, null, valid)
        }
        assertThrows(RequestProfileRejection::class.java) {
            generic.prepare(input(), "public", true, HttpHeaders.EMPTY, null, invalid)
        }
        val supplier = validator(chat, profile = "kimi-chat")
        val rejection = assertThrows(RequestProfileRejection::class.java) {
            supplier.prepare(input(), "public", true, HttpHeaders.EMPTY, null, valid)
        }
        assertEquals("kimi-chat", rejection.profile)
    }

    @Test fun prepaidThinkingAndCompatibilityCannotUndoTheCapOrChangeASafeThinkingMode() {
        val cap = attempt(chat, rule("max_tokens", "32", "capOutput"))
        val request = input("""$messages,"max_tokens":200,"reasoning_effort":"high"""")
        val result = validator(chat).prepare(request, "public", true, grant, null, cap)
        assertEquals(32, result.get("max_completion_tokens").intValue())
        assertFalse(result.has("max_tokens"))
        val compat = RuntimeCatalog.Compat(emptyList(), listOf("max_completion_tokens -> max_tokens"), false)
        val aliased = validator(chat, compat = compat).prepare(input("""$messages,"max_completion_tokens":50"""),
            "public", true, grant, null, cap)
        assertEquals(32, aliased.get("max_tokens").intValue())
        assertFalse(aliased.has("max_completion_tokens"))
        val hybrid = validator(chat, provider = "bailian-beijing", model = "qwen-plus")
        val unsafe = listOf(Body("delete", "enable_thinking", null, null, null), rule("enable_thinking", "true"))
        for (rewrite in unsafe) {
            assertThrows(PrepaidRequestRejected::class.java) {
                hybrid.prepare(input("""$messages,"enable_thinking":false"""), "public", true, grant, null, attempt(chat, rewrite))
            }
        }
        val anthropic = ChatApi.MESSAGES
        val thinking = input("""$messages,"thinking":{"type":"enabled","budget_tokens":1024}""")
        assertThrows(PrepaidRequestRejected::class.java) {
            validator(anthropic).prepare(thinking, "public", true, grant, null, attempt(anthropic, rule("max_tokens", "1024", "capOutput")))
        }
    }
}
