package org.zooway.control.pricing.preview

import org.zooway.common.i18n.uiText
import org.zooway.common.i18n.UiLanguage
import org.zooway.common.billing.measurement.InferenceMeasure
import org.zooway.common.billing.measurement.InferenceMeasure.Basis
import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.billing.RealtimeFunding
import org.zooway.common.catalog.InferenceApi
import org.zooway.control.pricing.*
import org.zooway.control.pricing.preview.PricingPreviewQuery.Route
import org.zooway.control.pricing.preview.PricingPreviewQuery.Subject
import java.math.BigDecimal
import org.springframework.web.server.ResponseStatusException

/** Inspect the same ceiling and rate functions as wallet admission, without asking a wallet for funds or a lease.
 * A postpaid team with no credit limit has no team-level hold. An individual Key can still carry a budget. */
internal fun PricingQuery.previewAdmission(subject: Subject, model: String, route: Route, usage: SampleUsage,
                                           tariff: Tariff?, discount: BigDecimal?): List<String> {
    if (!subject.prepaid && subject.currency == null) return emptyList()
    val issues = mutableListOf<String>()
    if (subject.currency == null) issues += uiText("pricing.noWallet")
    if (tariff == null || discount == null) issues += uiText("pricing.noTariff")
    else if (subject.currency != null && tariff.currency != subject.currency)
        issues += uiText("pricing.currency", subject.currency)
    try {
        when (route.api) {
            in prepaidChatApis, "openai-batch" -> {
                if (route.contextWindow <= 0) issues += uiText("pricing.context")
                if (route.maxOutput <= 0) issues += uiText("pricing.output")
                if (tariff == null || discount == null) return issues
                val missing = mutableMapOf<String, String>()
                checkBatchRates("sale", tariff, missing)
                if (missing.isNotEmpty()) issues += uiText("pricing.prepaidUnit",
                    missing.keys.joinToString(UiLanguage.current().listSeparator) { it.substringAfterLast('.') })
                else if (route.api in prepaidChatApis && issues.isEmpty()) {
                    val endpoint = PrepaidEndpoint(route.endpoint, route.provider, route.contextWindow, route.maxOutput)
                    prepaidTextAmount(tariff, discount, endpoint, route.maxOutput, webSearch = usage.native?.key == "searchCall")
                }
            }
            in prepaidMediaApis -> {
                if (!route.hasMediaLimits) return issues + uiText("pricing.mediaLimit")
                val (limits, window, output) = mediaBounds(model, route.api, route.endpoint)
                usage.native?.let { checkSampleLimits(it, limits, issues) }
                if (tariff == null || discount == null) return issues
                val authorized = authorizeInference(route.api, limits, inferenceExample(route.api), window, output, tariff.rates.native)
                prepaidMediaAmount(route.api, limits.target().providerModel(), authorized, tariff, discount)
            }
            RealtimeFunding.API -> {
                if (!RealtimeFunding.supportsModel(route.outboundModel)) issues += uiText("pricing.voiceLimit")
                if (tariff != null && tariff.defaultUnitPrice == null && !tariff.rates.native.keys.containsAll(realtimeUnits))
                    issues += uiText("pricing.voiceUnit",
                        (realtimeUnits - tariff.rates.native.keys).joinToString(UiLanguage.current().listSeparator))
            }
            else -> issues += uiText("pricing.unsupported")
        }
    } catch (failure: ResponseStatusException) {
        if (failure.statusCode.value() !in setOf(422, 503)) throw failure
        val reason = failure.reason.orEmpty()
        issues += when {
            reason.startsWith("Missing prepaid") && ": " in reason -> uiText("pricing.prepaidUnit", reason.substringAfterLast(": "))
            reason.startsWith("Configure rates.native.searchCall") -> uiText("pricing.search")
            reason.startsWith("Reconfirm") -> uiText("pricing.reconfirm")
            reason.startsWith("Set the model context") -> uiText("pricing.embedding")
            reason.startsWith("Confirm the endpoint") -> uiText("pricing.rerank")
            reason.startsWith("Confirm the single-block") -> uiText("pricing.audio")
            else -> uiText("pricing.configuration", reason)
        }
    }
    return issues
}

/** A single text input or measurable recording is sufficient to check the configured basis, never to quote usage. */
private fun inferenceExample(api: String): InferenceMeasure? {
    val basis = when (api) {
        InferenceApi.EMBEDDINGS.id -> Basis.TEXT_BYTES
        InferenceApi.RERANK.id -> Basis.SEARCH_UNITS
        InferenceApi.SPEECH.id -> Basis.CHARACTERS
        InferenceApi.TRANSCRIPTIONS.id, InferenceApi.TRANSLATIONS.id -> Basis.AUDIO_SECONDS
        else -> return null
    }
    return InferenceMeasure(basis, 1, 1)
}

private fun checkSampleLimits(sample: NativeQuantity, limits: MediaPrepaidLimits, issues: MutableList<String>) {
    val key = sample.key
    val maximum = when {
        key.startsWith("videoSecond") -> limits.maxVideoSeconds()
        key.startsWith("videoOutputTokens.") -> limits.maxVideoTokens()
        key.startsWith("imageOutput") -> limits.maxOutputImages()
        key.startsWith("imageInput") || key == "videoInputImage" -> limits.maxInputImages() ?: 0
        else -> null
    }
    if (maximum != null && sample.quantity > maximum.toLong().toBigDecimal()) issues += uiText("pricing.exceeds", maximum)
    if (key.startsWith("videoSecond.") && limits.videoResolution() != null && key.substringAfter('.') != limits.videoResolution())
        issues += uiText("pricing.resolution", limits.videoResolution())
    if (key == "videoOutputTokens.withVideo" && limits.allowVideoInput() != true) issues += uiText("pricing.videoInput")
}
