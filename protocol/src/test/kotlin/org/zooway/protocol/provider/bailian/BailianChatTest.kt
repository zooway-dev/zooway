package org.zooway.protocol.provider.bailian

import org.zooway.common.catalog.ChatApi
import org.zooway.protocol.TestProviders
import org.zooway.protocol.catalog.UpstreamAuth
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.llm.validation.RequestProfiles
import org.zooway.protocol.transport.OutboundHeaders
import org.zooway.protocol.transport.UpstreamProxy
import java.net.URI
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

internal class BailianChatTest {
    private val mapper = JsonMapper.builder().build()
    private fun obj(json: String) = mapper.readTree(json) as ObjectNode

    @Test fun `cache aliases are counted once and native TTL breakdowns drive billing`() {
        val chat = BailianChatTokenUsage()
        val usage = obj("""{"prompt_tokens":2304,"completion_tokens":128,"total_tokens":2432,
            "prompt_tokens_details":{"cached_tokens":0,"cache_write_tokens":2048,"cache_creation_input_tokens":2048,
            "cache_creation":{"ephemeral_5m_input_tokens":512,"ephemeral_1h_input_tokens":1536}}}""")
        val result = chat.reconcile(usage)
        assertEquals("consistent", result["status"].asString())
        assertEquals(2304, result["cacheMissTokens"].intValue())
        assertEquals(2048, result["cacheWriteTokens"].intValue())
        assertEquals(1536, result["cacheWrite1hTokens"].intValue())
        usage.withObjectProperty("prompt_tokens_details").put("cache_creation_input_tokens", 9)
        assertEquals("inconsistent", chat.reconcile(usage)["status"].asString())

        val responses = BailianResponsesTokenUsage()
        val raw = obj("""{"input_tokens":4498,"output_tokens":32,"total_tokens":4530,"input_tokens_details":{
            "cached_tokens":2,"cache_write_tokens":4488,"cache_write_tokens_details":{"ttl_5m_tokens":48,"ttl_1h_tokens":4440}}}""")
        assertEquals(4440, responses.reconcile(raw)["cacheWrite1hTokens"].intValue())
        val fields = raw.withObjectProperty("input_tokens_details")
        fields.remove("cache_write_tokens_details")
        assertTrue(responses.reconcile(raw)["cacheWrite1hTokens"].isNull)
        fields.remove("cache_write_tokens")
        fields.put("cache_creation_input_tokens", 488)
        fields.withObjectProperty("cache_creation").put("ephemeral_5m_input_tokens", 488)
        assertEquals(0, responses.reconcile(raw)["cacheWrite1hTokens"].intValue())

        val messages = BailianMessagesTokenUsage()
        val message = obj("""{"input_tokens":8,"output_tokens":128,"cache_read_input_tokens":20,"cache_creation_input_tokens":2048,
            "prompt_tokens_details":{"cached_tokens":20},"cache_creation":{"ephemeral_5m_input_tokens":0,"ephemeral_1h_input_tokens":2048}}""")
        assertEquals(2076, messages.reconcile(message)["inputTokens"].intValue())
        assertEquals(2204, messages.reconcile(message)["totalTokens"].intValue())
        message.withObjectProperty("prompt_tokens_details").put("cached_tokens", 55)
        assertEquals("inconsistent", messages.reconcile(message)["status"].asString())
        assertTrue(chat.reconcile(obj("""{"prompt_tokens":123}"""))["cacheHitTokens"].isNull)
    }

    @Test fun `Beijing transport resolves the workspace or the configured origin`() {
        val workspace = BailianSettings(workspaceId = "studio-1")
        assertEquals(URI("https://studio-1.cn-beijing.maas.aliyuncs.com"), workspace.origin)
        val images = BailianOpenAiImage().createPath
        assertEquals(URI("https://studio-1.cn-beijing.maas.aliyuncs.com/compatible-mode/v1/images/generations"),
            workspace.transport(workspace.origin).baseUrl.resolve(images))
        val catalogBase = URI("https://studio-2.cn-beijing.maas.aliyuncs.com")
        assertEquals(URI("https://studio-2.cn-beijing.maas.aliyuncs.com/compatible-mode/v1/images/generations"),
            workspace.transport(catalogBase).baseUrl.resolve(images))
        val origin = URI("http://127.0.0.1:8088")
        assertEquals(origin, BailianSettings(baseUrl = origin, workspaceId = "studio-1").origin)
        assertThrows(IllegalArgumentException::class.java) { BailianSettings(workspaceId = "bad/workspace") }
    }

    @Test fun `shared workspace references are refused while complete history and public inputs remain usable`() {
        val names = ChatApi.entries.map(ChatApi::profile) + listOf("bailian-chat", "bailian-responses", "bailian-messages")
        val profiles = RequestProfiles(names.associateWith { "classpath:validation/$it.json" }, emptyMap(), mapper, TestProviders.formatProviders)
        val endpoint = UpstreamEndpoint("bl-model", BailianSettings.PROVIDER, "qwen4-max", null, URI("http://127.0.0.1"), "TEST_TOKEN",
            OutboundHeaders.compile("bl-model", emptyMap(), emptyMap()), UpstreamProxy(), UpstreamAuth.BEARER, true)
        fun check(api: ChatApi, json: String) = profiles.validate(obj(json), api, null, endpoint, BailianSettings.chatProfiles.getValue(api.profile))
        fun responses(extras: String) = """{"model":"qwen4-max","input":"hello",$extras}"""
        check(ChatApi.RESPONSES, responses(""""store":false,"tools":[{"type":"function","name":"file_search"}]"""))
        check(ChatApi.CHAT_COMPLETIONS, """{"model":"qwen4-max","messages":[{"role":"user","content":[
            {"type":"video_url","video_url":{"url":["https://example.test/frame.jpg","data:image/png;base64,AAAA"]}}]}]}""")
        for (extras in listOf(""""previous_response_id":"resp-other"""", """"tools":[{"type":"namespace","tools":[
                {"type":"file_search","vector_store_ids":["other-team"]}]}]""",
            """"tools":[{"type":"code_interpreter","container":"cntr_other"}]""")) {
            assertThrows(ResponseStatusException::class.java) { check(ChatApi.RESPONSES, responses(extras)) }
        }
        assertThrows(ResponseStatusException::class.java) { check(ChatApi.RESPONSES, """{"model":"qwen4-max","input":[{"id":"a-saved-item"}]}""") }
        assertThrows(ResponseStatusException::class.java) { check(ChatApi.MESSAGES, """{"model":"qwen4-max","messages":[{"role":"user","content":"hello"}]}""") }
    }
}
