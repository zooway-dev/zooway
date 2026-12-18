package org.zooway.protocol.provider.bailian

import org.zooway.protocol.catalog.UpstreamAuth
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.transport.OutboundHeaders
import org.zooway.protocol.transport.UpstreamProxy
import java.net.URI
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

internal class BailianRealtimeUsageTest {
    private val mapper = JsonMapper.shared()
    private val plus = "qwen-audio-3.1-realtime-plus"
    private val flash = "qwen-audio-3.1-realtime-flash"

    private fun endpoint(model: String = plus, outbound: String? = null, provider: String = BailianSettings.PROVIDER) =
        UpstreamEndpoint("test", provider, model, outbound, URI("https://example.org"), "",
            OutboundHeaders.compile("test", emptyMap(), emptyMap()), UpstreamProxy(), UpstreamAuth.BEARER, null)

    private fun native() = mapper.readTree("""{"total_tokens":377,"input_tokens":336,"output_tokens":41,
        "input_tokens_details":{"text_tokens":228,"audio_tokens":108},
        "output_tokens_details":{"text_tokens":9,"audio_tokens":32}}""") as ObjectNode

    private fun receipt(raw: JsonNode?, status: String = "completed", target: UpstreamEndpoint = endpoint()) =
        bailianRealtimeUsage(raw, status, target)

    @Test fun `session handshake and prepaid admission agree on the outbound model`() {
        val adapter = BailianRealtimeAdapter()
        val target = UpstreamEndpoint("test", BailianSettings.PROVIDER, "published", flash, URI("https://example.org"), "",
            OutboundHeaders.compile("test", mapOf("X-Workspace" to "local"), emptyMap()),
            UpstreamProxy(), UpstreamAuth.BEARER, null, managedKey = "fixture-token")
        assertTrue(adapter.supportsPrepaid(target))
        assertFalse(adapter.supportsPrepaid(endpoint(plus, "unsupported")))
        assertEquals(URI("wss://example.org/api-ws/v1/realtime?model=$flash"), adapter.uri(target))
        val headers = adapter.headers(target)
        assertEquals("local", headers.getFirst("X-Workspace"))
        assertEquals("Bearer fixture-token", headers.getFirst(HttpHeaders.AUTHORIZATION))
        assertEquals(503, assertThrows(ResponseStatusException::class.java) {
            adapter.headers(endpoint())
        }.statusCode.value())
    }

    @Test fun regionalQwenAudioKeepsTheSameMeteringWithoutChangingCompatibleProviders() {
        val regional = receipt(native(), target = endpoint(provider = "bailian.ap-southeast-1"))
        assertEquals(receipt(native()), regional)
        assertTrue(requireNotNull(regional)["_textOutputIncludedInAudio"].booleanValue())
        val compat = requireNotNull(receipt(native(), target = endpoint(provider = "bailian-compat")))
        assertFalse(compat.has("_textOutputIncludedInAudio"))
        assertFalse(compat.has("cached_tokens"))
    }

    @Test fun `Beijing Qwen Audio completes billable cache evidence and keeps the original audio transcript count`() {
        for (target in listOf(endpoint(), endpoint("local-alias", flash))) {
            val raw = native()
            val original = raw.deepCopy()
            val measured = requireNotNull(receipt(raw, target = target))
            assertEquals(0, measured["cached_tokens"].intValue())
            assertTrue(measured["_textOutputIncludedInAudio"].booleanValue())
            assertEquals(9, measured.at("/output_tokens_details/text_tokens").intValue())
            assertEquals(41, measured["output_tokens"].intValue())
            assertEquals(377, measured["total_tokens"].intValue())
            assertEquals(original, raw)
        }
        val flashReply = mapper.readTree("""{"total_tokens":50,"input_tokens":37,"output_tokens":13,
            "input_tokens_details":{"text_tokens":30,"audio_tokens":7},"output_tokens_details":{"text_tokens":3,"audio_tokens":10}}""")
        val flashReceipt = requireNotNull(receipt(flashReply, target = endpoint(flash)))
        assertEquals(0L, flashReceipt["cached_tokens"].longValue())
        assertTrue(flashReceipt["_textOutputIncludedInAudio"].booleanValue())
        assertEquals(3, flashReceipt.at("/output_tokens_details/text_tokens").intValue())
        assertEquals(50, flashReceipt["total_tokens"].intValue())
        assertEquals(0L, requireNotNull(receipt(native().putNull("output_token_details")))["cached_tokens"].longValue())
        val text = native().put("total_tokens", 237).put("input_tokens", 228).put("output_tokens", 9)
        text.withObjectProperty("input_tokens_details").remove("audio_tokens")
        text.withObjectProperty("output_tokens_details").remove("audio_tokens")
        val measured = requireNotNull(receipt(text))
        assertEquals(0, measured["cached_tokens"].intValue())
        assertFalse(measured.has("_textOutputIncludedInAudio"))
    }

    @Test fun `omitted cache is not inferred from incomplete conflicting or alternative native evidence`() {
        val partials = listOf(
            native().apply { remove("total_tokens") },
            native().put("total_tokens", 376),
            native().put("_invalidMetering", true),
            native().put("input_tokens", Long.MAX_VALUE).put("total_tokens", 0),
            native().apply { withObjectProperty("input_tokens_details").put("audio_tokens", 107) },
            native().apply { withObjectProperty("output_tokens_details").putNull("audio_tokens") },
            native().apply { withObjectProperty("input_tokens_details").putNull("cached_tokens") },
            native().apply { withObjectProperty("input_tokens_details").putObject("cached_tokens_details") },
            native().putNull("cached_tokens"),
            native().apply { putObject("input_token_details").put("cached_tokens", 3) },
            native().apply { withObjectProperty("output_tokens_details").put("text_tokens", "9") },
        )
        for (raw in partials) assertFalse(requireNotNull(receipt(raw)).has("cached_tokens"), raw.toString())
        assertFalse(requireNotNull(receipt(native(), status = "cancelled")).has("cached_tokens"))
        assertTrue(requireNotNull(receipt(partials.last()))["_invalidMetering"].booleanValue())
        assertNull(receipt(null))
        assertNull(receipt(mapper.readTree("null")))
        assertNull(receipt(mapper.createObjectNode()))
        assertTrue(requireNotNull(receipt(mapper.readTree("[]")))["_invalidMetering"].booleanValue())
    }

    @Test fun `explicit cache fields and other providers keep their own evidence`() {
        for (count in listOf(0L, 12L)) {
            val raw = native()
            val counts = raw.withObjectProperty("input_tokens_details")
            counts.put("cached_tokens", count).putObject("cached_tokens_details").put("audio_tokens", count)
            val result = requireNotNull(receipt(raw))
            assertFalse(result.has("cached_tokens"))
            assertEquals(count, result.at("/input_tokens_details/cached_tokens").longValue())
            assertEquals(count, result.at("/input_tokens_details/cached_tokens_details/audio_tokens").longValue())
        }
        val forged = native().put("_textOutputIncludedInAudio", true)
        for (target in listOf(endpoint(plus, "qwen3.8-omni-flash-realtime"), endpoint("custom"),
                endpoint(provider = "custom"))) {
            val result = requireNotNull(receipt(forged, target = target))
            assertFalse(result.has("cached_tokens"))
            assertFalse(result.has("_textOutputIncludedInAudio"))
        }
    }
}
