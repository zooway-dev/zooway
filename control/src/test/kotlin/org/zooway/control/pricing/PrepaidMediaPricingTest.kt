package org.zooway.control.pricing

import org.zooway.common.media.MediaPrepaidLimits
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal

internal class PrepaidMediaPricingTest {
    private val mapper = JsonMapper.builder().build()
    private fun tariff(vararg rates: Pair<String, String>) =
        Tariff("CNY", Rates(native = rates.associate { (k, v) -> k to v.toBigDecimal() }), BigDecimal("1.5"), emptyMap())
    private fun quote(api: String, model: String, limits: MediaPrepaidLimits, card: Tariff) =
        prepaidMediaAmount(api, model, limits, card, BigDecimal(".2")).stripTrailingZeros()
    private fun exceeds(api: String, limits: MediaPrepaidLimits, json: String) =
        prepaidMediaUsageExceeds(mapper.readTree(json), api, limits)

    @Test fun `a fixed small Qwen output still reserves the more expensive remote reference image tier`() {
        val limits = MediaPrepaidLimits(2, 1, null, null, false, "1024x1024", null)
        val card = tariff("imageOutput.qima_output_1k" to "2", "imageInput.qima_input_1k" to ".3", "imageInput.qima_input_2k" to "5")
        assertEquals(BigDecimal("2.7"), quote("openai-images", "qwen-image-3.0", limits, card))
        val missingInput = tariff("imageOutput.qima_output_1k" to "2", "imageInput.qima_input_1k" to ".3")
        assertThrows(ResponseStatusException::class.java) { quote("dashscope-image-async", "qwen-image-3.0", limits, missingInput) }
        assertTrue(exceeds("openai-images", limits, """{"usage":{"output_image_type":"qima_output_2k"}}"""))
        assertFalse(exceeds("openai-images", limits, """{"usage":{"input_image_type":"qima_input_2k","input_image_count":1,"output_image_type":"qima_output_1k"}}"""))
        assertTrue(exceeds("openai-images", limits, """{"usage":{"width":2048,"height":1024}}"""))
    }

    @Test fun `every Seedream layer reserves the higher output tier even with a provisioned endpoint alias`() {
        val limits = MediaPrepaidLimits(3, 1, null, null, false)
        val card = tariff("imageOutput.2610000px" to "1", "imageOutput.4630000px" to "2", "imageInput" to ".5")
        assertEquals(BigDecimal("1.95"), quote("ark-images", SEEDREAM_55, limits, card))
        val result = mapper.readTree("""{"api":"ark-images","event":"media_upstream_result","usageFinal":true,"endpointId":"operator-endpoint",
            "providerModel":"$SEEDREAM_55","outboundModel":"ep-demo","resultCount":2,
            "usage":{"generated_images":2,"input_images":1,"output_sizes":["1024x1024","2048x2048"]}}""")
        val actual = priceNativeUsage(card, BigDecimal(".2"), result, emptyMap())
        assertEquals(BigDecimal("1.05"), actual.amount!!.stripTrailingZeros())
        assertFalse(prepaidMediaUsageExceeds(result, "ark-images", limits))
        assertTrue(exceeds("ark-images", limits, """{"resultCount":4,"usage":{"generated_images":4}}"""))
        val incomplete = tariff("imageOutput.2610000px" to "1", "imageInput" to ".5")
        assertThrows(ResponseStatusException::class.java) { quote("ark-images", SEEDREAM_55, limits, incomplete) }
    }

    @Test fun `videos reserve the full billable interval or the contracted token ceiling including input video`() {
        val video = MediaPrepaidLimits(null, 0, 30, null, true, null, "720p")
        val perSecond = tariff("videoSecond.720p" to "2")
        assertEquals(BigDecimal("18"), quote("dashscope-video", "wan3.0-video", video, perSecond))
        assertThrows(ResponseStatusException::class.java) {
            quote("dashscope-video", "wan3.0-video", MediaPrepaidLimits(null, 0, 10, null, true), perSecond)
        }
        assertThrows(ResponseStatusException::class.java) { quote("dashscope-video", "unverified-model", video, perSecond) }
        assertTrue(exceeds("dashscope-video", video, """{"usage":{"duration":30.01}}"""))
        val noFootage = MediaPrepaidLimits(null, 0, 10, null, false)
        assertTrue(exceeds("dashscope-video", noFootage, """{"usage":{"input_seconds":1,"duration":5}}"""))
        val tokens = MediaPrepaidLimits(null, 0, 30, 1_000_000L, true)
        val perToken = tariff("videoOutputTokens.withoutVideo" to "8", "videoOutputTokens.withVideo" to "4")
        assertEquals(BigDecimal("2.4"), quote("ark-video", "seedance", tokens, perToken))
        assertTrue(exceeds("ark-video", tokens, """{"usage":{"total_tokens":1000001}}"""))
        assertTrue(exceeds("ark-video", tokens, """{"usage":{"tool_usage":{"web_search":1}}}"""))
        assertFalse(exceeds("ark-video", tokens, """{"usage":{"total_tokens":1000000,"has_input_video":true}}"""))
        assertThrows(ResponseStatusException::class.java) { validateMediaLimits("ark-video", MediaPrepaidLimits(null, 0, 30, null, true)) }
    }
}
