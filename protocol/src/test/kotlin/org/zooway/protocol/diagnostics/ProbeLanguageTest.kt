package org.zooway.protocol.diagnostics

import org.zooway.common.catalog.ChatApi
import org.zooway.common.i18n.UiLanguage
import org.zooway.common.media.MediaApi
import org.zooway.protocol.TestProviders
import org.zooway.protocol.catalog.UpstreamAuth
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.media.testMediaHandlers
import org.zooway.protocol.transport.OutboundHeaders
import org.zooway.protocol.transport.UpstreamProxy
import java.net.URI
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

internal class ProbeLanguageTest {
    private val mapper = JsonMapper.builder().build()

    @Test fun `a translated estimate does not change the provider payload or metering`() {
        val endpoint = UpstreamEndpoint("test", "supplier", "qwen-image-3.0", null,
            URI.create("https://private.cn-beijing.maas.aliyuncs.com"), "",
            OutboundHeaders.compile("test", emptyMap(), emptyMap()), UpstreamProxy(), UpstreamAuth.BEARER, false)
        fun plan(language: UiLanguage) = mediaProbePlan(mapper, 7L, endpoint,
            testMediaHandlers.getValue(MediaApi.OPENAI_IMAGE), null, TestProviders.transports, language)
        val en = plan(UiLanguage.from("en"))
        val zh = plan(UiLanguage.from(null))
        assertEquals("Text to image · 1 image · 1024x1024", en.at("/estimate/spec").asString())
        assertNotEquals(zh.at("/estimate/spec"), en.at("/estimate/spec"))
        assertEquals(zh.at("/estimate/usage"), en.at("/estimate/usage"))
        assertEquals(zh.path("mediaBody"), en.path("mediaBody"))
        assertEquals(1, en.at("/mediaBody/n").asInt())
    }

    @Test fun `probe status is stable and a redacted provider preview stays verbatim`() {
        val result = mapper.createObjectNode().put("ok", true).put("httpStatus", 200).put("bodyText", "{}")
        fun verdict() = probeVerdict(mapper, ChatApi.CHAT_COMPLETIONS, "base_liveness", result, UiLanguage.EN)
        val success = verdict()
        assertEquals("pass", success.path("status").asString())
        assertEquals("Observed in the provider response", success.path("detail").asString())
        result.put("ok", false).put("httpStatus", 400).put("bodyText", "供应商反馈 [redacted]")
        val failure = verdict()
        assertEquals("fail", failure.path("status").asString())
        assertEquals("供应商反馈 [redacted]", failure.path("detail").asString())
    }
}
