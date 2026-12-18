package org.zooway.control.pricing.preview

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
    if (subject.currency == null) issues += "团队缺少预付钱包"
    if (tariff == null || discount == null) issues += "缺少生效的对客价格或折扣"
    else if (subject.currency != null && tariff.currency != subject.currency)
        issues += "对客报价币种与结算币种 ${subject.currency} 不匹配，无法预授权"
    try {
        when (route.api) {
            in prepaidChatApis, "openai-batch" -> {
                if (route.contextWindow <= 0) issues += "未填写模型上下文窗口"
                if (route.maxOutput <= 0) issues += "未填写模型最大输出 Token"
                if (tariff == null || discount == null) return issues
                val missing = mutableMapOf<String, String>()
                checkBatchRates("sale", tariff, missing)
                if (missing.isNotEmpty()) issues += "预授权缺少对客费项 " + missing.keys.joinToString("、") { it.substringAfterLast('.') }
                else if (route.api in prepaidChatApis && issues.isEmpty()) {
                    val endpoint = PrepaidEndpoint(route.endpoint, route.provider, route.contextWindow, route.maxOutput)
                    prepaidTextAmount(tariff, discount, endpoint, route.maxOutput, webSearch = usage.native?.key == "searchCall")
                }
            }
            in prepaidMediaApis -> {
                if (!route.hasMediaLimits) return issues + "接入点未配置此协议的媒体预付限制"
                val (limits, window, output) = mediaBounds(model, route.api, route.endpoint)
                usage.native?.let { checkSampleLimits(it, limits, issues) }
                if (tariff == null || discount == null) return issues
                val authorized = authorizeInference(route.api, limits, inferenceExample(route.api), window, output, tariff.rates.native)
                prepaidMediaAmount(route.api, limits.target().providerModel(), authorized, tariff, discount)
            }
            RealtimeFunding.API -> {
                if (!RealtimeFunding.supportsModel(route.outboundModel)) issues += "无法确认此实时语音型号的预付上限"
                if (tariff != null && tariff.defaultUnitPrice == null && !tariff.rates.native.keys.containsAll(realtimeUnits))
                    issues += "实时语音预授权缺少对客费项 " + (realtimeUnits - tariff.rates.native.keys).joinToString("、")
            }
            else -> issues += "此协议不支持预授权"
        }
    } catch (failure: ResponseStatusException) {
        if (failure.statusCode.value() !in setOf(422, 503)) throw failure
        val reason = failure.reason.orEmpty()
        issues += when {
            reason.startsWith("Missing prepaid") && ": " in reason -> "预授权缺少对客费项 " + reason.substringAfterLast(": ")
            reason.startsWith("Configure rates.native.searchCall") -> "联网搜索缺少 searchCall 单价"
            reason.startsWith("Reconfirm") -> "接入点目标已改变，请重新确认媒体预付限制"
            reason.startsWith("Set the model context") -> "未填写向量模型上下文窗口，且未确认字节计量"
            reason.startsWith("Confirm the endpoint") -> "未确认重排检索计费单位"
            reason.startsWith("Confirm the single-block") -> "未确认音频单段计量或模型上下文与最大输出限制"
            else -> "预授权配置不满足要求（$reason）"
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
    if (maximum != null && sample.quantity > maximum.toLong().toBigDecimal()) issues += "示例用量超过媒体预付上限 $maximum"
    if (key.startsWith("videoSecond.") && limits.videoResolution() != null && key.substringAfter('.') != limits.videoResolution())
        issues += "视频预付仅允许 ${limits.videoResolution()}"
    if (key == "videoOutputTokens.withVideo" && limits.allowVideoInput() != true) issues += "此预付配置不允许视频输入"
}
