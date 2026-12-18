package org.zooway.protocol.llm.validation

import org.zooway.protocol.llm.transport.text
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/** The provider credential is shared. Walk native content envelopes, leaving text, tool arguments and JSON schemas opaque. */
internal fun independentMedia(request: JsonNode, inlineOnly: Boolean, state: JsonNode? = null): Boolean {
    val lists = ArrayDeque<JsonNode>()
    fun enqueue(node: JsonNode?) { if (node != null && node.isArray) lists.addLast(node) }
    enqueue(request.get("messages"))
    enqueue(request.get("input"))
    enqueue(state)
    while (lists.isNotEmpty()) {
        for (item in lists.removeLast()) {
            if (item !is ObjectNode) continue
            if (item.hasNonNull("file_id") || item.path("type").asString("") == "item_reference") return false
            if (!inlineOnly) {
                if (item.hasNonNull("id") && item.size() == 1) return false
                val content = item.path("content")
                if (item.path("role").asString("") == "system" && content.isString &&
                    content.stringValue().trimStart().startsWith("fileid://", true)) return false
                if (!allowedUrl(item, "audio_url") || !allowedUrl(item.path("input_audio"), "audio_url")) return false
            }
            if (!allowedUrl(item, "image_url", inline = inlineOnly) || !allowedUrl(item, "video_url", inline = inlineOnly, frames = !inlineOnly) ||
                !allowedUrl(item, "file_url")) return false
            if (item.path("file").hasNonNull("file_id") || !allowedUrl(item.path("file"), "file_url")) return false
            val source = item.path("source")
            val type = item.path("type").asString("")
            if (source.hasNonNull("file_id") || source.path("type").asString("") == "file" ||
                !allowedUrl(source, "url", inline = inlineOnly && (type == "image" || type == "video"))) return false
            enqueue(item.get("content"))
            enqueue(item.get("output"))
        }
    }
    return true
}

private fun allowedUrl(part: JsonNode, field: String, inline: Boolean = false, frames: Boolean = false): Boolean {
    val entry = part.get(field) ?: return true
    if (entry.hasNonNull("file_id")) return false
    val url = if (entry.isObject) entry.get("url") else entry
    if (url == null) return false
    fun allowed(node: JsonNode) = node.isString && node.stringValue().let {
        it.startsWith("data:", true) || (!inline && (it.startsWith("https://", true) || it.startsWith("http://", true)))
    }
    return if (frames && url.isArray) url.all(::allowed) else allowed(url)
}
