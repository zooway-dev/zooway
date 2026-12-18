package org.zooway.protocol.provider.ark

import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.protocol.media.allowMediaFields
import org.zooway.protocol.media.checkImageInputs
import org.zooway.protocol.media.fixedMediaValue
import org.zooway.protocol.media.invalidPrepaidMedia
import org.zooway.protocol.media.mediaImageReferences
import org.zooway.protocol.media.mediaObject
import org.zooway.protocol.media.setMediaInt
import tools.jackson.databind.node.ObjectNode

internal fun preparePrepaidArkImage(body: ObjectNode, model: String, limits: MediaPrepaidLimits) {
    body.allowMediaFields("model", "prompt", "image", "size", "response_format", "output_format", "watermark", "seed", "stream",
        "layer_decomposition", "layer_decomposition_options")
    val max = limits.maxOutputImages() ?: invalidPrepaidMedia("Missing prepaid image limit")
    if (max < 1) invalidPrepaidMedia("Invalid prepaid image limit")
    limits.checkImageInputs(mediaImageReferences(body.get("image")))
    body.fixedMediaValue("size", limits.imageSize())
    val layered = body.path("layer_decomposition").asBoolean(false)
    if (!layered) {
        if (body.has("layer_decomposition_options")) invalidPrepaidMedia("Layer options require layer decomposition")
        return
    }
    if (model.startsWith("doubao-seedream-5-5-")) {
        val options = body.mediaObject("layer_decomposition_options")
        options.allowMediaFields("max_images", "text_recognition")
        options.setMediaInt("max_images", minOf(30, max), 2, minOf(max, 100))
    } else if (max < 17) invalidPrepaidMedia("This Seedream model requires a reservation for up to 17 output layers")
}

internal fun preparePrepaidArkVideo(body: ObjectNode, limits: MediaPrepaidLimits) {
    body.allowMediaFields("model", "content", "resolution", "ratio", "duration", "seed", "watermark", "generate_audio", "service_tier", "tools")
    val seconds = limits.maxVideoSeconds() ?: invalidPrepaidMedia("Missing prepaid video duration")
    if ((limits.maxVideoTokens() ?: 0L) <= 0L) invalidPrepaidMedia("Missing prepaid video token ceiling")
    body.setMediaInt("duration", minOf(5, seconds), 4, minOf(30, seconds))
    body.fixedMediaValue("resolution", limits.videoResolution())
    if (body.has("tools") && !body.path("tools").let { it.isArray && it.isEmpty }) invalidPrepaidMedia("Prepaid video excludes provider tools")
    var images = 0
    for (part in body.path("content")) {
        val type = part.path("type").asString("")
        when (type) {
            "text" -> {
                part.allowMediaFields("type", "text")
                // Ark also parses --parameters at the end of the prompt; use only the explicit reserved parameters.
                if (part.path("text").asString("").contains("--")) invalidPrepaidMedia("Use explicit video parameters instead of -- options")
            }
            "image_url", "video_url" -> {
                part.allowMediaFields("type", type, "role")
                part.path(type).allowMediaFields("url")
                if (type == "image_url") images++
                else if (limits.allowVideoInput() != true) invalidPrepaidMedia("Video references are outside this prepaid limit")
            }
            else -> invalidPrepaidMedia("Unsupported prepaid video input")
        }
    }
    limits.checkImageInputs(images)
}
