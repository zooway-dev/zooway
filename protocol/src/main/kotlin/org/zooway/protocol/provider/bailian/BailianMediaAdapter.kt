package org.zooway.protocol.provider.bailian

import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.media.MediaApi
import org.zooway.protocol.media.MediaApiHandler
import org.zooway.protocol.media.MediaProbe
import org.zooway.protocol.media.MediaTaskList
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.node.ObjectNode

internal abstract class BailianMediaAdapter(
    override val api: MediaApi,
    override val createPath: String,
    override val tasks: MediaTaskList? = null,
) : MediaApiHandler {
    override fun usage(request: ObjectNode?, result: ObjectNode?, inputVideo: Boolean?) = bailianMediaUsage(result?.get("usage"))
    protected fun invalid(message: String): Nothing = throw ResponseStatusException(HttpStatus.BAD_REQUEST, message)
}

internal abstract class BailianImage(api: MediaApi, path: String, tasks: MediaTaskList? = null) : BailianMediaAdapter(api, path, tasks) {
    private val openAi = api == MediaApi.OPENAI_IMAGE

    override fun preparePrepaid(body: ObjectNode, model: String, limits: MediaPrepaidLimits) =
        preparePrepaidBailianImage(body, openAi, limits)

    override fun validateInput(request: ObjectNode, model: String) {
        if (!request.path("input").path("messages").let { it.isArray && !it.isEmpty }) invalid("Expected input.messages")
    }

    override fun resultCount(result: ObjectNode) = bailianImageCount(result)

    override fun probe(plan: MediaProbe): String? {
        val model = plan.model.substringAfterLast('/')
        if (model !in setOf("qwen-image-3.0-pro", "qwen-image-3.0", "qwen-image-2.1-pro", "qwen-image-2.1-turbo")) return null
        val size = plan.limits?.imageSize() ?: "1024x1024"
        val width = size.substringBefore('x').toInt()
        val height = size.substringAfter('x').toInt()
        if (openAi) {
            plan.body.put("prompt", plan.prompt).put("n", 1).put("size", size)
        } else {
            plan.body.putObject("input").putArray("messages").addObject().put("role", "user")
                .putArray("content").addObject().put("text", plan.prompt)
            plan.body.putObject("parameters").put("n", 1).put("size", size.replace('x', '*'))
        }
        plan.usage.put("image_count", 1).put("width", width).put("height", height)
        if (model.startsWith("qwen-image-3.")) {
            val tier = if (width.toLong() * height <= 2_250_000) "qima_output_1k" else "qima_output_2k"
            plan.usage.put("input_image_count", 0).put("output_image_type", tier)
        }
        return plan.language.text("probe.imageSpec", size)
    }
}

@Component
internal class BailianOpenAiImage : BailianImage(MediaApi.OPENAI_IMAGE, "/compatible-mode/v1/images/generations") {
    override fun validateInput(request: ObjectNode, model: String) {
        if (request.get("prompt")?.takeIf { it.isString }?.stringValue().isNullOrBlank()) invalid("Expected a non-empty prompt")
        if (request.has("stream") && !request.path("stream").let { it.isBoolean && !it.booleanValue() }) invalid("Streaming images are unavailable")
    }

    override fun resultCount(result: ObjectNode) = result.get("data")?.takeIf { it.isArray }?.size()
}

@Component
internal class BailianSyncImage : BailianImage(MediaApi.IMAGE_SYNC, "/api/v1/services/aigc/multimodal-generation/generation")

@Component
internal class BailianAsyncImage : BailianImage(MediaApi.IMAGE_ASYNC, "/api/v1/services/aigc/image-generation/generation", BailianMediaTasks)

@Component
internal class BailianVideo : BailianMediaAdapter(MediaApi.VIDEO, "/api/v1/services/aigc/video-generation/video-synthesis", BailianMediaTasks) {
    override fun preparePrepaid(body: ObjectNode, model: String, limits: MediaPrepaidLimits) =
        preparePrepaidBailianVideo(body, model, limits)

    override fun validateInput(request: ObjectNode, model: String) {
        val input = request.get("input") as? ObjectNode ?: invalid("Expected a video input object")
        if (input.path("prompt").takeIf { it.isString }?.stringValue().isNullOrBlank() &&
            !input.path("media").let { it.isArray && !it.isEmpty } && !input.path("multi_prompt").let { it.isArray && !it.isEmpty }) {
            invalid("Expected a prompt or media input")
        }
    }

    override fun resultCount(result: ObjectNode) = bailianVideoCount(result)

    // Only use verified text-only inputs. Reference-only models must never be tried with arbitrary URLs.
    override fun probe(plan: MediaProbe): String? {
        val model = plan.model.removePrefix("bailian/")
        val (resolution, seconds) = when (model) {
            "wan2.7-t2v", "wan2.7-t2v-2026-06-12" -> "720p" to 2
            "wan3.0-video", "wan3.0-video-prime" -> "480p" to 2
            "kling/kling-v3-turbo-video-generation", "kling/kling-v4-video-generation",
            "kling/kling-v4-omni-reference-video-generation" -> "720p" to 3
            "MiniMax/MiniMax-H3" -> "768p" to 4
            else -> return null
        }
        plan.body.putObject("input").put("prompt", plan.prompt)
        val parameters = plan.body.putObject("parameters").put("duration", seconds)
        if (model.startsWith("kling/")) parameters.put("mode", "std") else parameters.put("resolution", resolution.uppercase())
        plan.usage.put("duration", seconds).put("resolution", resolution).put("image_count", 0)
        return plan.language.text("probe.videoSpec", resolution.uppercase(), seconds)
    }
}
