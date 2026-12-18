package org.zooway.protocol.media

import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.delegation.MediaJson
import org.zooway.common.media.MediaApi
import org.zooway.protocol.billing.checkTarget
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

internal class PrepaidMediaRequestTest {
    private val mapper = JsonMapper.builder().build()
    private fun body(json: String) = mapper.readTree(json) as ObjectNode
    private fun assertText(expected: String, actual: JsonNode) {
        assertTrue(actual.isString)
        assertEquals(expected, actual.stringValue())
    }

    private fun prepare(api: MediaApi, model: String, limits: MediaPrepaidLimits, json: String): ObjectNode =
        body(json).also { request ->
            val handler = testMediaHandlers.getValue(api)
            handler.preparePrepaid(request, model, limits)
            handler.validate(request, model)
        }

    @Test fun `dispatch rejects a missing grant target or a stale provider model or provisioned endpoint`() {
        val policy = MediaPrepaidLimits(1, 0, null, null, false)
        val issued = policy.forTarget("provider", "模型-é", "ep-wire")
        val header = MediaJson(mapper, 2048).headerValue(issued)
        assertTrue(header.all { it.code in 32..126 })
        val received = mapper.readValue(header, MediaPrepaidLimits::class.java)
        assertEquals(issued, received)
        received.checkTarget("provider", "模型-é", "ep-wire")
        assertThrows(ResponseStatusException::class.java) { policy.checkTarget("provider", "模型-é", "ep-wire") }
        assertThrows(ResponseStatusException::class.java) { issued.checkTarget("other-provider", "模型-é", "ep-wire") }
        assertThrows(ResponseStatusException::class.java) { issued.checkTarget("provider", "old-model", "ep-wire") }
        assertThrows(ResponseStatusException::class.java) { issued.checkTarget("provider", "模型-é", "ep-replaced") }
    }

    @Test fun `Qwen applies the funded image count and size to both wire formats`() {
        val limits = MediaPrepaidLimits(2, 1, null, null, false, "1024x1024", null)
        val model = "qwen-image-3.0"
        val single = prepare(MediaApi.OPENAI_IMAGE, model, limits, """{"model":"m","prompt":"cat"}""")
        assertEquals(1, single.path("n").intValue())
        assertText("1024x1024", single.path("size"))
        val input = """{"messages":[{"role":"user","content":[{"text":"cat"},{"image":"https://media.example/cat.png"}]}]}"""
        val async = prepare(MediaApi.IMAGE_ASYNC, model, limits, """{"input":$input,"parameters":{"n":2}}""")
        assertText("1024*1024", async.path("parameters").path("size"))
        for (json in listOf("""{"prompt":"cat","n":3}""", """{"prompt":"cat","n":0}""", """{"prompt":"cat","n":null}""",
            """{"prompt":"cat","size":"2048x2048"}""", """{"prompt":"cat","image":["https://media.example/1","https://media.example/2"]}""",
            """{"prompt":"cat","extra_body":{"n":99}}""")) {
            assertThrows(ResponseStatusException::class.java) { prepare(MediaApi.OPENAI_IMAGE, model, limits, json) }
        }
    }

    @Test fun `layer requests include the background in the funded total`() {
        val image = "https://media.example/cat.png"
        val layers = """{"layer_decomposition":true,"image":"$image"}"""
        val funded = MediaPrepaidLimits(3, 1, null, null, false)
        val seedream55 = "doubao-seedream-5-5-261028"
        val request = prepare(MediaApi.ARK_IMAGE, seedream55, funded, layers)
        assertEquals(3, request.at("/layer_decomposition_options/max_images").intValue())
        assertThrows(ResponseStatusException::class.java) {
            prepare(MediaApi.ARK_IMAGE, seedream55, funded, """{"layer_decomposition":true,"image":"$image","layer_decomposition_options":{"max_images":4}}""")
        }
        val flash = "doubao-seedream-5-0-flash-260915"
        assertThrows(ResponseStatusException::class.java) { prepare(MediaApi.ARK_IMAGE, flash, funded, layers) }
        prepare(MediaApi.ARK_IMAGE, flash, MediaPrepaidLimits(17, 1, null, null, false), layers)
        assertThrows(ResponseStatusException::class.java) {
            prepare(MediaApi.ARK_IMAGE, seedream55, funded, """{"prompt":"cat","sequential_image_generation":"auto"}""")
        }
    }

    @Test fun `video duration and references are bounded and Ark cannot override the explicit limit in prompt text`() {
        val seconds = MediaPrepaidLimits(null, 0, 4, null, false, null, "720p")
        val wan = prepare(MediaApi.VIDEO, "wan3.0-video", seconds, """{"input":{"prompt":"cat"}}""")
        assertEquals(4, wan.at("/parameters/duration").intValue())
        assertText("720P", wan.at("/parameters/resolution"))
        val kling = "kling/kling-v4-video-generation"
        assertText("std", prepare(MediaApi.VIDEO, kling, seconds, """{"input":{"prompt":"cat"}}""").at("/parameters/mode"))
        assertThrows(ResponseStatusException::class.java) {
            prepare(MediaApi.VIDEO, kling, seconds, """{"input":{"prompt":"cat"},"parameters":{"mode":"pro"}}""")
        }
        for (input in listOf("""{"prompt":"cat","media":[{"type":"reference_video","url":"https://media.example/cat.mp4"}]}""",
            """{"prompt":"cat","first_frame_url":"https://media.example/cat.png"}""")) {
            assertThrows(ResponseStatusException::class.java) { prepare(MediaApi.VIDEO, "wan3.0-video", seconds, """{"input":$input}""") }
        }
        val tokens = MediaPrepaidLimits(null, 0, 5, 80_000L, false)
        val text = """[{"type":"text","text":"a moving cat"}]"""
        val ark = prepare(MediaApi.ARK_VIDEO, "seedance", tokens, """{"content":$text}""")
        assertEquals(5, ark.path("duration").intValue())
        for (request in listOf("""{"content":$text,"duration":-1}""", """{"content":$text,"duration":6}""",
            """{"content":$text,"tools":[{"type":"web_search"}]}""", """{"content":[{"type":"text","text":"a moving cat --duration 30"}]}""")) {
            assertThrows(ResponseStatusException::class.java) { prepare(MediaApi.ARK_VIDEO, "seedance", tokens, request) }
        }
    }
}
