package org.zooway.common.billing

import org.zooway.common.billing.measurement.InferenceMeasure
import org.zooway.common.billing.measurement.InferenceMeasure.Basis
import org.zooway.common.billing.measurement.measureInference
import org.zooway.common.billing.measurement.pcmWavSeconds
import org.zooway.common.catalog.InferenceApi
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

internal class InferenceMeasurementTest {
    private val mapper = JsonMapper.builder().build()
    private fun measure(api: InferenceApi, json: String) = measureInference(api, mapper.readTree(json) as ObjectNode)

    @Test fun `UTF8 byte contracts explicit token sequences and spoken Unicode characters have distinct bounds`() {
        assertEquals(InferenceMeasure(Basis.TEXT_BYTES, 8, 2), measure(InferenceApi.EMBEDDINGS, """{"input":["中🙂","x"]}"""))
        assertEquals(InferenceMeasure(Basis.TOKEN_IDS, 3, 2), measure(InferenceApi.EMBEDDINGS, """{"input":[[0,1],[2]]}"""))
        assertEquals(InferenceMeasure(Basis.CHARACTERS, 2, 1), measure(InferenceApi.SPEECH, """{"input":"中🙂"}"""))
        val grant = InferenceMeasure(Basis.MODEL_WINDOWS, 1024, 1)
        assertFalse(grant.covers(measure(InferenceApi.EMBEDDINGS, """{"input":["a","b"]}""")))
    }

    @Test fun `PCM duration requires actual sample bytes and internally consistent lengths`() {
        val wav = ByteBuffer.allocate(44 + 8002).order(ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray()).putInt(wav.capacity()-8).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(8000).putInt(8000).putShort(1).putShort(8)
            .put("data".toByteArray()).putInt(8002)
        assertEquals(2L, pcmWavSeconds(wav.array()))
        val body = mapper.createObjectNode()
        body.putObject("input_audio").put("format", "wav").put("data", Base64.getEncoder().withoutPadding().encodeToString(wav.array()))
        val atGateway = measureInference(InferenceApi.TRANSCRIPTIONS, body)
        assertEquals(InferenceMeasure(Basis.AUDIO_SECONDS, 2, 1), atGateway)
        assertEquals(atGateway, measureInference(InferenceApi.TRANSCRIPTIONS, body, wav.array()))
        assertNull(pcmWavSeconds(wav.array().copyOf(100)))
        wav.putInt(28,16000)
        assertNull(pcmWavSeconds(wav.array()))
    }

    @Test fun `long rerank documents are not priced as a short document by counting only the array`() {
        val long = mapper.createObjectNode().put("query","q")
        long.putArray("documents").add("a".repeat(1300)).add("中")
        assertEquals(InferenceMeasure(Basis.SEARCH_UNITS, 14, 2), measureInference(InferenceApi.RERANK, long))
        long.put("query","q".repeat(500))
        assertNull(measureInference(InferenceApi.RERANK, long))
    }
}
