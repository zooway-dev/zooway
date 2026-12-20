package org.zooway.protocol.provider.ark

import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.media.MediaApi
import org.zooway.common.media.MediaSubmission
import org.zooway.common.media.validMediaId
import org.zooway.common.observability.RuntimeEvent
import org.zooway.protocol.media.MediaApiHandler
import org.zooway.protocol.media.MediaProbe
import org.springframework.stereotype.Component
import tools.jackson.databind.node.ObjectNode

internal abstract class ArkMediaAdapter : MediaApiHandler {
    override fun recordFacts(event: RuntimeEvent, result: ObjectNode?, inputVideo: Boolean?, webSearch: Boolean?) {
        result?.get("model")?.takeIf { it.isString }?.stringValue()?.takeIf(::validMediaId)?.let { event["reportedModel"] = it }
    }
}

@Component
internal class ArkImageHandler : ArkMediaAdapter() {
    override val api = MediaApi.ARK_IMAGE
    override val createPath = "/api/v3/images/generations"
    override fun preparePrepaid(body: ObjectNode, model: String, limits: MediaPrepaidLimits) = preparePrepaidArkImage(body, model, limits)
    override fun validateInput(request: ObjectNode, model: String) = ArkImage.validate(request, model)
    override fun resultCount(result: ObjectNode) = ArkImage.resultCount(result)
    override fun hasExpectedCount(request: ObjectNode?, model: String, result: ObjectNode, count: Int?) =
        ArkImage.hasExpectedCount(request, model, result, count)
    override fun usage(request: ObjectNode?, result: ObjectNode?, inputVideo: Boolean?) = ArkImage.usage(request, result)

    override fun probe(plan: MediaProbe): String? {
        val size = plan.limits?.imageSize() ?: when (plan.model) {
            "doubao-seedream-5-0-flash-260915" -> "2048x2048"
            "doubao-seedream-5-5-261028" -> "1024x1024"
            else -> return null
        }
        plan.body.put("prompt", plan.prompt).put("size", size)
        plan.usage.put("generated_images", 1).put("input_images", 0).putArray("output_sizes").add(size)
        return plan.language.text("probe.imageSpec", size)
    }
}

@Component
internal class ArkVideoHandler : ArkMediaAdapter() {
    override val api = MediaApi.ARK_VIDEO
    override val tasks = ArkMediaTasks
    override val taskFields = ArkVideo
    override val createPath = ArkMediaTasks.path
    override fun preparePrepaid(body: ObjectNode, model: String, limits: MediaPrepaidLimits) = preparePrepaidArkVideo(body, limits)
    override fun validateInput(request: ObjectNode, model: String) = ArkVideo.validate(request)
    override fun resultCount(result: ObjectNode) = ArkVideo.resultCount(result)
    override fun usage(request: ObjectNode?, result: ObjectNode?, inputVideo: Boolean?) = ArkVideo.usage(result, inputVideo)
    override fun inputVideo(payload: ObjectNode?, submission: MediaSubmission?) = payload?.let(::hasArkInputVideo) ?: submission?.hasInputVideo()
    override fun webSearch(payload: ObjectNode?, submission: MediaSubmission?) = payload?.let(::requestsArkWebSearch) ?: submission?.webSearchRequested()

    override fun recordFacts(event: RuntimeEvent, result: ObjectNode?, inputVideo: Boolean?, webSearch: Boolean?) {
        if (inputVideo != null) event["hasInputVideo"] = inputVideo
        if (webSearch != null) event["webSearchRequested"] = webSearch
        else if (result?.hasNonNull("tools") == true) event["webSearchRequested"] = requestsArkWebSearch(result)
        ArkVideo.nativeStatus(result)?.let { event["nativeStatus"] = it }
        super.recordFacts(event, result, inputVideo, webSearch)
    }

    override fun probe(plan: MediaProbe): String? {
        if (plan.model != "doubao-seedance-2-5-flash-261115") return null
        plan.body.putArray("content").addObject().put("type", "text").put("text", plan.prompt)
        plan.body.put("duration", 4).put("resolution", "480p").put("ratio", "1:1")
        val tokens = 640 * 640 * 4 * 24 / 1024
        if (plan.limits?.maxVideoTokens()?.let { it < tokens } == true)
            plan.estimate.put("blocked", plan.language.text("probe.videoLimit", tokens))
        plan.usage.put("completion_tokens", tokens).put("has_input_video", false).put("resolution", "480p")
        return plan.language.text("probe.videoTokens", tokens)
    }
}
