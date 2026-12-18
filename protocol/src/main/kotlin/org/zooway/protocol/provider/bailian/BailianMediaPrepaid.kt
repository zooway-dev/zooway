package org.zooway.protocol.provider.bailian

import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.protocol.media.allowMediaFields
import org.zooway.protocol.media.checkImageInputs
import org.zooway.protocol.media.fixedMediaValue
import org.zooway.protocol.media.invalidPrepaidMedia
import org.zooway.protocol.media.mediaImageReferences
import org.zooway.protocol.media.mediaObject
import org.zooway.protocol.media.setMediaInt
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

internal fun preparePrepaidBailianImage(body: ObjectNode, openAi: Boolean, limits: MediaPrepaidLimits) {
    val parameters = if (openAi) {
        body.allowMediaFields("model", "prompt", "image", "size", "n", "stream", "response_format", "seed", "watermark", "negative_prompt", "prompt_extend")
        limits.checkImageInputs(mediaImageReferences(body.get("image")))
        body
    } else {
        body.allowMediaFields("model", "input", "parameters")
        val input = body.path("input")
        input.allowMediaFields("messages")
        limits.checkImageInputs(messageImageCount(input.path("messages")))
        body.mediaObject("parameters").also { it.allowMediaFields("n", "size", "seed", "watermark", "negative_prompt", "prompt_extend") }
    }
    parameters.setMediaInt("n", 1, 1, minOf(6, limits.maxOutputImages() ?: 0))
    parameters.fixedMediaValue("size", if (openAi) limits.imageSize() else limits.imageSize()?.replace('x', '*'))
}

private fun messageImageCount(messages: JsonNode): Int {
    if (!messages.isArray) invalidPrepaidMedia("Expected image input messages")
    var images = 0
    for (message in messages) {
        message.allowMediaFields("role", "content")
        val parts = message.path("content")
        if (!parts.isArray) invalidPrepaidMedia("Expected image input content")
        for (part in parts) {
            part.allowMediaFields("text", "image")
            if (part.has("image")) {
                if (!part.get("image").isString) invalidPrepaidMedia("Expected one image reference per content block")
                images++
            }
        }
    }
    return images
}

internal fun preparePrepaidBailianVideo(body: ObjectNode, model: String, limits: MediaPrepaidLimits) {
    body.allowMediaFields("model", "input", "parameters")
    val seconds = limits.maxVideoSeconds() ?: invalidPrepaidMedia("Missing prepaid billable seconds")
    val parameters = body.mediaObject("parameters")
    parameters.allowMediaFields("duration", "resolution", "ratio", "aspect_ratio", "mode", "audio", "generate_audio",
        "seed", "watermark", "prompt_extend")
    parameters.setMediaInt("duration", minOf(5, seconds), 1, seconds)
    val kling = model.removePrefix("bailian/").startsWith("kling/")
    if (kling) {
        if (parameters.has("resolution")) invalidPrepaidMedia("Kling uses mode to select its resolution")
        val mode = when (limits.videoResolution()) {
            null -> null
            "720p" -> "std"
            "1080p" -> "pro"
            else -> invalidPrepaidMedia("Unsupported prepaid Kling resolution")
        }
        parameters.fixedMediaValue("mode", mode)
    } else {
        if (parameters.has("mode")) invalidPrepaidMedia("Use resolution to select the prepaid video tier")
        parameters.fixedMediaValue("resolution", limits.videoResolution()?.uppercase())
    }
    val input = body.path("input")
    input.allowMediaFields("prompt", "negative_prompt", "media", "img_url", "first_frame_url", "last_frame_url")
    var images = listOf("img_url", "first_frame_url", "last_frame_url").sumOf { mediaImageReferences(input.get(it)) }
    val media = input.get("media")
    if (media != null && !media.isArray) invalidPrepaidMedia("Expected video input media")
    for (part in media ?: emptyList<JsonNode>()) {
        part.allowMediaFields("type", "url")
        if (!part.path("url").isString) invalidPrepaidMedia("Expected one reference URL")
        when (part.path("type").asString("")) {
            "first_frame", "last_frame", "reference_image", "image_url", "middle_frame" -> images++
            "reference_video" -> if (limits.allowVideoInput() != true) invalidPrepaidMedia("Video references are outside this prepaid limit")
            else -> invalidPrepaidMedia("Unsupported prepaid video reference")
        }
    }
    limits.checkImageInputs(images)
}
