package org.zooway.control.pricing

import org.zooway.common.catalog.InferenceApi
import org.zooway.common.billing.measurement.InferenceMeasure
import org.zooway.common.billing.measurement.InferenceMeasure.Basis
import org.zooway.common.media.MediaPrepaidLimits
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode
import java.math.BigDecimal

internal fun authorizeInference(api: String, config: MediaPrepaidLimits, input: InferenceMeasure?, window: Long, output: Long,
                               rates: Map<String, BigDecimal>): MediaPrepaidLimits {
    if (api !in InferenceApi.IDS || "inferenceCall" in rates) return config
    fun unsupported(): Nothing = throw ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "Input has no enforceable bound for this prepaid tariff")
    val grant = when (api) {
        InferenceApi.EMBEDDINGS.id -> when (input?.basis()) {
            Basis.TOKEN_IDS -> input
            Basis.TEXT_BYTES -> when {
                config.inferenceMeter() == "byte-bpe" -> input
                window <= 0 || window > Long.MAX_VALUE / input.inputs() -> unavailablePrepaidPrice("Set the model context window or confirm its byte-BPE input meter")
                else -> InferenceMeasure(Basis.MODEL_WINDOWS, window * input.inputs(), input.inputs())
            }
            else -> unsupported()
        }
        InferenceApi.RERANK.id -> {
            if (config.inferenceMeter() != "cohere-search") unavailablePrepaidPrice("Confirm the endpoint's Cohere search unit contract")
            input?.takeIf { it.basis() == Basis.SEARCH_UNITS } ?: unsupported()
        }
        InferenceApi.SPEECH.id -> input?.takeIf { it.basis() == Basis.CHARACTERS } ?: unsupported()
        else -> when {
            "transcriptionSecond" in rates -> input?.takeIf { it.basis() == Basis.AUDIO_SECONDS } ?: unsupported()
            config.inferenceMeter() != "single-block-tokens" || window < 1 || output !in 1..window ->
                unavailablePrepaidPrice("Confirm the single-block transcription contract and its model token limits")
            input?.basis() !in setOf(Basis.AUDIO_SECONDS, Basis.SINGLE_RECORDING) -> unsupported()
            else -> InferenceMeasure(Basis.TRANSCRIPT_TOKENS, window, 1, output)
        }
    }
    return config.forInference(grant)
}

internal fun inferenceUpperAmount(measure: InferenceMeasure?, rates: Map<String, BigDecimal>, defaultUnitPrice: BigDecimal? = null): BigDecimal {
    fun rate(key: String) = rates[key] ?: defaultUnitPrice ?: unavailablePrepaidPrice("Missing prepaid inference rate: $key")
    if (measure == null) return rate("inferenceCall")
    val maximumRate = when (measure.basis()) {
        Basis.TOKEN_IDS, Basis.TEXT_BYTES, Basis.MODEL_WINDOWS ->
            maxOf(rate("textInput"), rates["cachedTextInput"] ?: BigDecimal.ZERO).movePointLeft(6)
        Basis.SEARCH_UNITS -> rate("rerankSearchUnit")
        Basis.CHARACTERS -> rate("speechCharacter")
        Basis.AUDIO_SECONDS -> rate("transcriptionSecond")
        Basis.TRANSCRIPT_TOKENS -> return (maxOf(rate("audioInput"), rate("textInput")) * measure.quantity().toBigDecimal() +
            rate("textOutput") * requireNotNull(measure.maxOutputTokens()).toBigDecimal()).movePointLeft(6)
        Basis.SINGLE_RECORDING -> unavailablePrepaidPrice("The recording has no authorized billable bound")
    }
    return maximumRate * measure.quantity().toBigDecimal()
}

/** The sale has already passed native unit validation. Test quantities even when a discount makes the excess free. */
internal fun measuredInferenceExceeds(usage: JsonNode, measure: InferenceMeasure): Boolean {
    val reported = usage.section("reported")
    val actual = when (measure.basis()) {
        Basis.TOKEN_IDS, Basis.TEXT_BYTES, Basis.MODEL_WINDOWS -> reported?.let {
            it.count("prompt_tokens") ?: it.count("input_tokens") ?: it.count("total_tokens")
        }
        Basis.SEARCH_UNITS -> reported?.count("search_units") ?: usage.section("billed_units")?.count("search_units")
        Basis.CHARACTERS -> usage.count("input_characters")
        Basis.AUDIO_SECONDS -> reported?.seconds("seconds") ?: usage.seconds("duration")
        Basis.TRANSCRIPT_TOKENS -> {
            val output = reported?.count("output_tokens") ?: return true
            if (output > requireNotNull(measure.maxOutputTokens()).toBigDecimal()) return true
            reported.count("input_tokens")
        }
        Basis.SINGLE_RECORDING -> return true
    }
    return actual == null || actual > measure.quantity().toBigDecimal()
}

/** Each tariff independently chooses per successful call or the native unit its supplier/contract sells. */
internal fun inferenceQuantities(api: String, meter: JsonNode, rates: Map<String, BigDecimal>): List<NativeQuantity> {
    if (meter.count("calls") != BigDecimal.ONE) invalidNative("invalid_inference_call_count")
    if ("inferenceCall" in rates) return listOf(NativeQuantity("inferenceCall", BigDecimal.ONE))
    val report = meter.section("reported")
    fun quantity(key: String, value: BigDecimal?): List<NativeQuantity> =
        listOf(NativeQuantity(key, value ?: invalidNative("missing_$key")))
    return when (api) {
        InferenceApi.EMBEDDINGS.id -> {
            val input = report?.let { agree(it.count("prompt_tokens"), it.count("input_tokens"), "input_tokens") }
            val total = agree(input, report?.count("total_tokens"), "embedding_tokens")
            val cached = report?.let { agree(it.section("prompt_tokens_details")?.count("cached_tokens"),
                it.section("input_tokens_details")?.count("cached_tokens"), "cached_tokens") }
            val cacheRate = rates["cachedTextInput"]
            val inputRate = rates["textInput"]
            if (cached == null && cacheRate != null && (inputRate == null || cacheRate.compareTo(inputRate) != 0))
                invalidNative("missing_cached_input")
            if (cached != null && (total == null || cached > total)) invalidNative("invalid_cached_input")
            if (cached == null || cached.signum() == 0 || "cachedTextInput" !in rates) quantity("textInput", total)
            else {
                listOf(NativeQuantity("textInput", requireNotNull(total) - cached), NativeQuantity("cachedTextInput", cached))
            }
        }
        InferenceApi.RERANK.id -> quantity("rerankSearchUnit",
            agree(report?.count("search_units"), meter.section("billed_units")?.count("search_units"), "search_units"))
        InferenceApi.SPEECH.id -> {
            if ("speechCharacter" !in rates && rates.keys.any { it in setOf("audioOutput", "textInput") })
                invalidNative("missing_speech_token_usage")
            quantity("speechCharacter", meter.count("input_characters"))
        }
        InferenceApi.TRANSCRIPTIONS.id, InferenceApi.TRANSLATIONS.id -> {
            if ("transcriptionSecond" in rates)
                quantity("transcriptionSecond", report?.seconds("seconds") ?: meter.seconds("duration"))
            else {
                val input = report?.count("input_tokens") ?: invalidNative("missing_input_tokens")
                val details = report.section("input_token_details") ?: invalidNative("missing_input_token_details")
                val audio = details.count("audio_tokens") ?: invalidNative("missing_audio_tokens")
                val text = details.count("text_tokens") ?: invalidNative("missing_text_tokens")
                if (audio + text != input) invalidNative("conflicting_input_tokens")
                listOf(NativeQuantity("audioInput", audio), NativeQuantity("textInput", text),
                    NativeQuantity("textOutput", report.count("output_tokens") ?: invalidNative("missing_text_output")))
            }
        }
        else -> invalidNative("unknown_inference_api")
    }
}
