package org.zooway.control.pricing

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal

internal class NativePricingTest {
    private val mapper = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build()
    @Test fun `an audio-only input attributes the known cache once even when the provider omits its modality`() {
        val counts = audioObservations(mapper.readTree("""{"input_tokens":10,"input_token_details":{"audio_tokens":10,"cached_tokens":3},
            "output_tokens":0}"""))
        assertEquals(mapOf("audioInputTokens" to 10.toBigDecimal(), "cachedAudioInputTokens" to 3.toBigDecimal(),
            "audioOutputTokens" to BigDecimal.ZERO), counts)
        val unknown = audioObservations(mapper.readTree("""{"input_tokens":10,"input_token_details":{"cached_tokens":3}}"""))
        assertNull(unknown["cachedAudioInputTokens"])
    }

    private fun bd(value: String) = BigDecimal(value)
    private fun tariff(vararg items: Pair<String, String>, multiplier: String = "1") = Tariff("CNY",
        Rates(native = items.associate { it.first to bd(it.second) }), bd(multiplier), mapOf("cardId" to "revision-1"))
    private fun event(api: String, usage: String, model: String = "example") = mapper.createObjectNode().apply {
        put("api", api)
        put("event", if (api == "realtime") "realtime_response_usage" else "media_upstream_result")
        put("outboundModel", model)
        put("usageFinal", true)
        set("usage", mapper.readTree(usage))
    }
    private fun price(card: Tariff, api: String, usage: String, model: String = "example") =
        priceNativeUsage(card, BigDecimal.ONE, event(api, usage, model), emptyMap())
    private fun amount(expected: String, value: Charge) {
        assertEquals("priced", value.status, value.detail.toString())
        assertEquals(0, bd(expected).compareTo(requireNotNull(value.amount)))
    }
    private fun detail(value: Charge): JsonNode = mapper.valueToTree(value.detail)

    @Test fun `specialized inference uses the units on its endpoint and customer tariffs independently`() {
        fun charge(api: String, usage: String, vararg rates: Pair<String, String>): Charge {
            val fact = event(api, usage).put("event", "inference_upstream_result")
            return priceNativeUsage(tariff(*rates), BigDecimal.ONE, fact, emptyMap())
        }
        val embeddings = """{"calls":1,"reported":{"prompt_tokens":10,"total_tokens":10,"prompt_tokens_details":{"cached_tokens":4}}}"""
        amount("0.000016", charge("openai-embeddings", embeddings, "textInput" to "2", "cachedTextInput" to "1"))
        amount("2.5", charge("openai-embeddings", embeddings, "inferenceCall" to "2.5"))
        amount("0.03", charge("cohere-rerank", """{"calls":1,"billed_units":{"search_units":3}}""", "rerankSearchUnit" to ".01"))
        amount(".5", charge("openai-audio-translations", """{"calls":1,"duration":2.5}""", "transcriptionSecond" to ".2"))
        amount(".006", charge("openai-audio-speech", """{"calls":1,"input_characters":3}""", "speechCharacter" to ".002"))
        val transcript = """{"calls":1,"reported":{"input_tokens":10,"input_token_details":{"audio_tokens":8,"text_tokens":2},"output_tokens":5}}"""
        amount(".000033", charge("openai-audio-transcriptions", transcript, "textInput" to "1", "audioInput" to "2", "textOutput" to "3"))
        assertEquals("missing_usage", charge("openai-embeddings", """{"calls":1}""", "textInput" to "2").status)
        assertEquals("missing_usage", charge("openai-embeddings", """{"calls":1,"reported":{"prompt_tokens":10}}""",
            "textInput" to "2", "cachedTextInput" to "1").status)
        assertEquals("missing_usage", charge("openai-audio-translations", """{"calls":1}""", "transcriptionSecond" to ".2").status)
    }

    @Test fun `Seedream prices successful layers individually and keeps reference inputs distinct`() {
        val photo = "doubao-seedream-5-5-261028"
        val rates = tariff("imageInput" to ".05", "imageOutput.2610000px" to ".13", "imageOutput.4630000px" to ".23", multiplier = "2")
        val raw = """{"generated_images":3,"input_images":2,"output_tokens":32000,"total_tokens":32000,
            "output_sizes":["2610x1000","2611x1000","4630x1000"],"layer_decomposition":true}"""
        val observed = event("ark-images", raw, "ep-123").put("endpointId", "ark-$photo").put("resultCount", 3)
        val charge = priceNativeUsage(rates, bd(".5"), observed, emptyMap())
        amount(".69", charge)
        val lines = detail(charge).path("lines")
        assertEquals(2, lines.at("/imageOutput.4630000px/quantity").intValue())
        assertEquals("missing_usage", price(rates, "ark-images", raw.replace("4630x1000", "4631x1000"), photo).status)
        assertEquals("missing_usage", price(rates, "ark-images", raw.replace("input_images", "unknown"), photo).status)
        assertEquals("missing_price", price(tariff("imageInput" to ".05"), "ark-images", raw, photo).status)
        assertEquals("missing_usage", price(rates, "ark-images", """{"input_images":1,"generated_images":1}""", photo).status)
        amount(".36", price(tariff("imageOutput" to ".12"), "ark-images", """{"generated_images":3}""", "doubao-seedream-5-0-flash-260915"))
        assertEquals("missing_usage", priceNativeUsage(rates, bd(".5"), observed.put("resultCount", 2), emptyMap()).status)
    }

    @Test fun `Seedance uses actual video tokens once at the original input type and bills reported searches`() {
        val rates = tariff("videoOutputTokens.withVideo" to "28", "videoOutputTokens.withoutVideo" to "46", "searchCall" to ".1")
        val raw = """{"completion_tokens":200000,"total_tokens":200000,"duration":30,"resolution":"720p",
            "has_input_video":true,"tool_usage":{"web_search":2}}"""
        amount("5.8", price(rates, "ark-video", raw))
        amount("9.4", price(rates, "ark-video", raw.replace("true", "false")))
        amount("0", price(tariff(), "ark-video", """{"completion_tokens":0}"""))
        assertEquals("missing_usage", price(rates, "ark-video", raw.replace("total_tokens\":200000", "total_tokens\":200001")).status)
        assertEquals("missing_usage", price(rates, "ark-video", """{"duration":30,"has_input_video":true}""").status)
        assertEquals("missing_usage", price(rates, "ark-video", """{"completion_tokens":1}""").status)
        assertEquals("missing_usage", price(rates, "ark-video", raw.replace("720p", "4k")).status)
        assertEquals("missing_price", price(tariff("videoSecond" to "1"), "ark-video", raw).status)
        val search = event("ark-video", """{"completion_tokens":200000,"has_input_video":true}""").put("webSearchRequested", true)
        assertEquals("missing_usage", priceNativeUsage(rates, BigDecimal.ONE, search, emptyMap()).status)
        search.withObjectProperty("usage").putObject("tool_usage").put("web_search", 0)
        amount("5.6", priceNativeUsage(rates, BigDecimal.ONE, search, emptyMap()))
    }

    @Test fun `image rates use supplier tiers before pixel fallback and snapshot the discounted line amounts`() {
        val card = tariff("imageInput.qima_input_1k" to ".04", "imageOutput.qima_output_2k" to ".1234567",
            "imageOutput.1024x2048" to "90", multiplier = "1.25")
        val observed = event("openai-images", """{"input_image_count":2,"output_image_count":3,"input_image_type":"qima_input_1k",
            "output_image_type":"qima_output_2k","output_width":1024,"output_height":2048}""", "qwen-image-3.0")
        val charge = priceNativeUsage(card, bd(".8"), observed, mapOf("groupId" to "group"))
        amount(".4503701", charge)
        val info = detail(charge)
        assertEquals("revision-1", info.path("cardId").asString())
        assertEquals("group", info.path("groupId").asString())
        assertEquals("PER_IMAGE", info.at("/lines/imageInput.qima_input_1k/unit").asString())
        assertEquals(2, info.at("/lines/imageInput.qima_input_1k/quantity").asInt())
        assertEquals(0, bd(".1234567").compareTo(info.at("/payableRates/native/imageOutput.qima_output_2k").decimalValue()))
        assertEquals(0, bd(".112592525").compareTo(info.path("discountAmount").decimalValue()))
        assertFalse(info.path("lines").has("imageOutput.1024x2048"))
    }

    @Test fun `legacy image meters charge exact width and height with no inferred input tier`() {
        val card = tariff("imageOutput.1024x1536" to ".126")
        val usage = """{"image_count":4,"width":1024,"height":1536}"""
        amount(".504", price(card, "dashscope-image-async", usage))
        val partial = event("openai-images", usage).put("resultCount", 3)
        assertEquals("missing_usage", priceNativeUsage(card, BigDecimal.ONE, partial, emptyMap()).status)
        assertEquals("missing_price", price(card, "dashscope-image-sync", usage.replace("1024", "800")).status)
        assertEquals("missing_usage", price(card, "dashscope-image-sync", """{"image_count":1,"width":1024}""").status)
        assertEquals("missing_usage", price(card, "openai-images", """{"output_image_count":1,"output_image_type":"qima_output_1k"}""").status)
        assertEquals("missing_usage", price(card, "openai-images", """{"image_count":1.5,"width":1024,"height":1536}""").status)
        amount("0", price(tariff(), "openai-images", """{"image_count":0}"""))
    }

    @Test fun `video uses fractional billable duration once and separates the actual MiniMax image surcharge`() {
        val card = tariff("videoSecond" to ".1", "videoSecond.720p" to ".25", "videoInputImage" to ".0512")
        val seconds = """{"duration":7.63,"input_video_duration":4.63,"output_video_duration":3.0,"SR":720,"video_count":1}"""
        val charge = price(card, "dashscope-video", seconds)
        amount("1.9075", charge)
        amount("1.90750000000000000025", price(card, "dashscope-video",
            """{"duration":7.630000000000000001,"SR":"720P"}"""))
        assertEquals("PER_SECOND", detail(charge).at("/lines/videoSecond.720p/unit").asString())
        val mini = """{"duration":8,"input_seconds":3,"output_seconds":5,"total_seconds":8,"image_count":2,"SR":"768"}"""
        amount(".9024", price(card, "dashscope-video", mini, "MiniMax/MiniMax-H3"))
        assertEquals("missing_usage", price(card, "dashscope-video", mini.replace("\"image_count\":2,", ""), "MiniMax/MiniMax-H3").status)
        assertEquals("missing_usage", price(card, "dashscope-video", mini.replace("\"duration\":8", "\"duration\":10"), "MiniMax/MiniMax-H3").status)
        assertEquals("missing_usage", price(card, "dashscope-video", """{"input_video_duration":4.63,"output_video_duration":3}""").status)
    }

    @Test fun `an unreported video resolution only prices a known flat tariff`() {
        val unknown = """{"duration":2}"""
        amount(".5", price(tariff("videoSecond" to ".25"), "dashscope-video", unknown))
        amount(".5", price(tariff("videoSecond" to ".25", "videoSecond.720p" to ".2500"), "dashscope-video", unknown))
        assertEquals("missing_usage", price(tariff("videoSecond" to ".25", "videoSecond.720p" to ".80"), "dashscope-video", unknown).status)
        assertEquals("missing_price", price(tariff("videoSecond.720p" to ".25"), "dashscope-video", """{"duration":2,"SR":"1080P"}""").status)
        assertEquals("missing_usage", price(tariff("videoSecond" to "1"), "dashscope-video", """{"duration":"2"}""").status)
    }

    @Test fun `realtime subtracts cached tokens from each input modality and charges actual search invocations`() {
        val raw = """{"total_tokens":38,"input_tokens":31,"output_tokens":7,
            "input_tokens_details":{"text_tokens":11,"audio_tokens":20,"cached_tokens":5,"cached_tokens_details":{"text_tokens":2,"audio_tokens":3}},
            "output_tokens_details":{"text_tokens":2,"audio_tokens":5},"plugins":{"search":{"count":2,"strategy":"agent"}}}"""
        val card = tariff("textInput" to "1", "audioInput" to "10", "cachedTextInput" to ".5", "cachedAudioInput" to "3",
            "textOutput" to "2", "audioOutput" to "8", "searchCall" to ".1", multiplier="1.5")
        val charge = priceNativeUsage(card, bd(".8"), event("realtime", raw), emptyMap())
        amount(".2402796", charge)
        val lines = detail(charge).path("lines")
        assertEquals(9, lines.at("/textInput/quantity").intValue())
        assertEquals(17, lines.at("/audioInput/quantity").intValue())
        assertEquals(3, lines.at("/cachedAudioInput/quantity").intValue())
        assertEquals("PER_CALL", lines.at("/searchCall/unit").asString())
        assertEquals("PER_MILLION_TOKENS", lines.at("/audioOutput/unit").asString())
    }

    @Test fun `audio includes its transcript price while measured output and text only turns stay intact`() {
        val card = tariff("textInput" to "1.5", "cachedTextInput" to ".15", "audioInput" to "6", "cachedAudioInput" to ".6",
            "textOutput" to "4.5", "audioOutput" to "12")
        val raw = """{"input_tokens":37,"output_tokens":13,"total_tokens":50,"cached_tokens":0,
            "input_tokens_details":{"text_tokens":30,"audio_tokens":7},
            "output_tokens_details":{"text_tokens":3,"audio_tokens":10},"_textOutputIncludedInAudio":true}"""
        val mixed = event("realtime", raw)
        val purchase = priceNativeUsage(card, BigDecimal.ONE, mixed, emptyMap())
        amount(".000207", purchase)
        assertEquals(10, detail(purchase).at("/lines/audioOutput/quantity").intValue())
        assertFalse(detail(purchase)["lines"].has("textOutput"))
        amount(".0001656", priceNativeUsage(card, bd(".8"), mixed, emptyMap()))
        assertEquals(50, mixed.at("/usage/total_tokens").intValue())
        assertEquals(3, mixed.at("/usage/output_tokens_details/text_tokens").intValue())

        val textOnly = raw.replace(""""text_tokens":3,"audio_tokens":10""", """"text_tokens":13""")
        amount(".0001455", price(card, "realtime", textOnly))
        amount(".0002205", price(card, "realtime", raw.replace(""","_textOutputIncludedInAudio":true""", "")))
        val unresolved = """{"input_tokens":0,"output_tokens":7,"_textOutputIncludedInAudio":true}"""
        assertEquals("missing_usage", price(tariff("textOutput" to "1", "audioOutput" to "1"), "realtime", unresolved).status)
        val onlyAudioPart = """{"input_tokens":0,"output_tokens_details":{"audio_tokens":10},"_textOutputIncludedInAudio":true}"""
        assertEquals("missing_usage", price(card, "realtime", onlyAudioPart).status)
        assertEquals("missing_usage", price(card, "realtime", raw.replace(":true", ":1")).status)
    }

    @Test fun `zero cache unknown cache and positive cache with an absent price stay distinct`() {
        val card = tariff("textInput" to "2", "audioInput" to "10", "textOutput" to "3")
        val raw = """{"input_tokens":7,"output_tokens":4,"input_token_details":{"text_tokens":7},"output_token_details":{"text_tokens":4}}"""
        assertEquals("missing_usage", price(card, "realtime", raw).status)
        val noCache = raw.replace("\"input_tokens\":7", "\"input_tokens\":7,\"cached_tokens\":0")
        amount(".000026", price(card, "realtime", noCache))
        assertEquals("missing_price", price(card, "realtime", noCache.replace("cached_tokens\":0", "cached_tokens\":2")).status)
        val equal = tariff("textInput" to "2", "cachedTextInput" to "2.00", "textOutput" to "3")
        val charge = price(equal, "realtime", raw)
        amount(".000026", charge)
        assertEquals(7, detail(charge).at("/lines/allTextInput/quantity").intValue())
        amount("0", price(tariff(), "realtime", """{"total_tokens":0}"""))
    }

    @Test fun `unreported text versus audio can safely use an explicitly equal price or remain pending`() {
        val raw = """{"input_tokens":15,"cached_tokens":5,"output_tokens":10}"""
        val card = tariff("textInput" to "2", "audioInput" to "2.0", "cachedTextInput" to ".5", "cachedAudioInput" to ".5",
            "textOutput" to "3", "audioOutput" to "3")
        val charge = price(card, "realtime", raw)
        amount(".0000525", charge)
        assertEquals(10, detail(charge).at("/lines/uncachedInput/quantity").intValue())
        assertEquals(5, detail(charge).at("/lines/cachedInput/quantity").intValue())
        assertEquals("missing_usage", price(tariff("textOutput" to "3", "audioOutput" to "4"), "realtime",
            """{"input_tokens":0,"output_tokens":10}""").status)
    }

    @Test fun `invalid totals aliased fields and nonfinal receipts cannot become zero charges`() {
        val sample = """{"input_tokens":4,"output_tokens":0,"cached_tokens":0,"input_tokens_details":{"text_tokens":4}}"""
        val card = tariff("textInput" to "2")
        val variations = listOf(sample.replace("text_tokens\":4", "text_tokens\":-4"), sample.replace("text_tokens\":4", "text_tokens\":\"4\""),
            sample.dropLast(1) + ""","input_token_details":{"text_tokens":0}}""", sample.dropLast(1) + ""","total_tokens":3}""",
            sample.replace("cached_tokens\":0", "cached_tokens\":5"), sample.dropLast(1) + ""","_invalidMetering":true}""",
            sample.dropLast(1) + ""","output_token_details":{"cached_tokens":1}}""",
            """{"input_tokens":9223372036854775807,"output_tokens":1,"cached_tokens":0}""",
            """{"input_tokens":0,"output_tokens":0,"plugins":{"search":{}}}""")
        for (invalid in variations) assertEquals("missing_usage", price(card, "realtime", invalid).status, invalid)
        assertEquals("missing_usage", priceNativeUsage(card, BigDecimal.ONE, event("realtime", sample).put("usageFinal", false), emptyMap()).status)
        assertNull(nativeRateUnit("videoSecond.720P"))
        assertNull(nativeRateUnit("imageOutput."))
        assertNull(nativeRateUnit("search"))
    }
}
