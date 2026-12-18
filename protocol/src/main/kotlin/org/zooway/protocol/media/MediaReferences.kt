package org.zooway.protocol.media

import java.net.URI
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

// The shared workspace credential has access to its own uploaded assets. Only client-supplied
// public URLs and inline data can cross this boundary. Prompt text can mention any URI.
private val mediaFields = setOf("image", "image_url", "img_url", "video", "video_url", "audio", "audio_url",
    "url", "reference_voice", "first_frame_url", "last_frame_url", "file_url")
private val privateIds = setOf("task_id", "asset_id", "file_id", "element_id", "voice_id", "workspace_id")

internal fun validateReferences(node: JsonNode) {
    if (node.isArray) node.forEach(::validateReferences)
    if (node !is ObjectNode) return
    for ((name, child) in node.properties()) {
        if (name in privateIds && !child.isNull) {
            invalidMediaReference("Shared workspace resource IDs are unavailable")
        }
        if (name in mediaFields) {
            if (child.isString) checkUrl(child.stringValue())
            if (child.isArray) {
                for (item in child) if (item.isString) checkUrl(item.stringValue())
            }
        }
        validateReferences(child)
    }
}

private fun checkUrl(value: String) {
    if (!value.startsWith("data:", ignoreCase = true) && !isMediaHttpUrl(value)) {
        invalidMediaReference("Media requires a public HTTP(S) URL or inline data")
    }
}

internal fun isMediaHttpUrl(value: String): Boolean {
    val resource = try { URI(value) } catch (_: java.net.URISyntaxException) { return false }
    return resource.scheme?.lowercase() in setOf("http", "https") && resource.host != null && resource.rawUserInfo == null
}

private fun invalidMediaReference(message: String): Nothing = throw ResponseStatusException(HttpStatus.BAD_REQUEST, message)
