package org.zooway.control.pricing

import org.zooway.common.billing.measurement.InferenceMeasure
import org.zooway.common.billing.measurement.InferenceMeasure.Basis
import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.catalog.InferenceApi
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal

internal class InferencePrepaidTest {
    private val mapper = JsonMapper.builder().build()
    private fun limits(meter: String? = null) = MediaPrepaidLimits(null,null,null,null,null,null,null,null,null,meter)

    @Test fun `unknown text tokenizers use the model window for each input and budget the more expensive cache tier`() {
        val basis = InferenceMeasure(Basis.TEXT_BYTES, 12, 2)
        val rates = mapOf("textInput" to BigDecimal.ONE,"cachedTextInput" to BigDecimal.TEN)
        val grant = authorizeInference(InferenceApi.EMBEDDINGS.id, limits(), basis, 1024, 0, rates).inference()
        assertEquals(InferenceMeasure(Basis.MODEL_WINDOWS, 2048, 2), grant)
        assertEquals(0, inferenceUpperAmount(grant, rates).compareTo(BigDecimal("0.02048")))
        assertEquals(basis, authorizeInference(InferenceApi.EMBEDDINGS.id, limits("byte-bpe"), basis, 1024, 0, rates).inference())
    }

    @Test fun `single-block audio authorizes input and output separately and cannot price a chunked endpoint`() {
        val rates = mapOf("audioInput" to BigDecimal.TEN, "textInput" to BigDecimal.ONE, "textOutput" to BigDecimal("20"))
        val input = InferenceMeasure(Basis.SINGLE_RECORDING, 1, 1)
        val api = InferenceApi.TRANSCRIPTIONS.id
        assertThrows(ResponseStatusException::class.java) { authorizeInference(api, limits(), input, 64, 12, rates) }
        val grant = authorizeInference(api, limits("single-block-tokens"), input, 64, 12, rates).inference()
        assertTrue(grant.covers(input))
        assertEquals(0, inferenceUpperAmount(grant, rates).compareTo(BigDecimal("0.00088")))
        assertTrue(measuredInferenceExceeds(mapper.readTree("""{"reported":{"input_tokens":1,"output_tokens":13}}"""),grant))
        assertFalse(measuredInferenceExceeds(mapper.readTree("""{"reported":{"input_tokens":64,"output_tokens":12}}"""),grant))
    }

    @Test fun `a fixed call needs no duration and duration pricing rejects an unmeasurable recording`() {
        val input = InferenceMeasure(Basis.SINGLE_RECORDING,1,1)
        val amount = ("inferenceCall" to BigDecimal.ONE)
        val api = InferenceApi.TRANSLATIONS.id
        assertNull(authorizeInference(api, limits(), input, 0, 0, mapOf(amount)).inference())
        val failure = assertThrows(ResponseStatusException::class.java) {
            authorizeInference(api, limits(), input, 0, 0, mapOf("transcriptionSecond" to BigDecimal.TEN))
        }
        assertEquals(422, failure.statusCode.value())
    }
}
