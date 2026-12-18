package org.zooway.protocol.diagnostics

import org.zooway.common.media.MediaPrepaidLimits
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

internal class MediaProbePlanTest {
    private val mapper = JsonMapper.builder().build()

    private fun plan(model: String, api: MediaApi, limits: MediaPrepaidLimits? = null) = mediaProbePlan(mapper, 7L,
        UpstreamEndpoint("test", "supplier", model, null, URI.create("https://private.cn-beijing.maas.aliyuncs.com"),
            "", OutboundHeaders.compile("test", emptyMap(), emptyMap()), UpstreamProxy(), UpstreamAuth.BEARER, false),
        testMediaHandlers.getValue(api), limits, TestProviders.transports)

    @Test fun oneImageInEveryShapeAndNoSupplierAddressInEstimate() {
        for (api in listOf(MediaApi.OPENAI_IMAGE, MediaApi.IMAGE_SYNC, MediaApi.IMAGE_ASYNC)) {
            val p = plan("qwen-image-3.0", api)
            assertEquals(1, p.at(if (api == MediaApi.OPENAI_IMAGE) "/mediaBody/n" else "/mediaBody/parameters/n").asInt())
            assertFalse(p.path("estimate").has("blocked"))
            assertEquals(1, p.at("/estimate/calls").asInt())
            assertEquals("cn-beijing", p.at("/estimate/region").asString())
            assertFalse(p.toString().contains("private"))
        }
        val seedream = plan("doubao-seedream-5-5-261028", MediaApi.ARK_IMAGE)
        assertFalse(seedream.path("estimate").has("blocked"))
        assertFalse(seedream.path("mediaBody").has("layer_decomposition"))
        assertEquals(1, seedream.at("/estimate/usage/usage/generated_images").asInt())
        assertNull(TestProviders.transports.probeRegion("unknown.example.invalid"))
    }

    @Test fun minimumVideoIsNotUpscaledToThePrepaidTier() {
        val wan = "wan2.7-t2v-2026-06-12"
        val limits = MediaPrepaidLimits(null, 0, 5, null, false, null, "720p")
        val p = plan(wan, MediaApi.VIDEO, limits)
        assertEquals("720P", p.at("/mediaBody/parameters/resolution").asString())
        assertEquals(2, p.at("/mediaBody/parameters/duration").asInt())
        assertFalse(p.path("estimate").has("blocked"))
        assertTrue(plan("wan3.0-video", MediaApi.VIDEO, limits).path("estimate").has("blocked"))
        val kling = plan("kling/kling-v4-video-generation", MediaApi.VIDEO, limits)
        assertEquals("std", kling.at("/mediaBody/parameters/mode").asString())
        assertEquals(3, kling.at("/mediaBody/parameters/duration").asInt())
        val minimax = plan("MiniMax/MiniMax-H3", MediaApi.VIDEO)
        assertEquals(4, minimax.at("/mediaBody/parameters/duration").asInt())
        assertEquals("768P", minimax.at("/mediaBody/parameters/resolution").asString())
        val unknown = plan("unknown", MediaApi.VIDEO)
        assertTrue(unknown.path("estimate").has("blocked"))
        assertEquals(0, unknown.at("/estimate/calls").asInt())
    }

    @Test fun arkTokenQuoteRespectsThePrepaidCeiling() {
        fun ark(tokens: Long) = plan("doubao-seedance-2-5-flash-261115", MediaApi.ARK_VIDEO,
            MediaPrepaidLimits(null, 0, 4, tokens, false, null, "480p"))
        val min = ark(38_400)
        assertFalse(min.path("estimate").has("blocked"))
        assertEquals(4, min.at("/mediaBody/duration").asInt())
        assertEquals("480p", min.at("/mediaBody/resolution").asString())
        assertEquals(38_400, min.at("/estimate/usage/usage/completion_tokens").asInt())
        assertTrue(ark(38_399).path("estimate").has("blocked"))
    }
}
