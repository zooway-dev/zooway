package org.zooway.gateway.api.paths

import org.zooway.common.access.ModelApiProbe
import org.zooway.common.catalog.InferenceApi
import org.zooway.common.config.ADMIN_API_PREFIX
import org.zooway.common.config.MODEL_API_PREFIX
import org.springframework.http.server.PathContainer
import org.springframework.web.util.pattern.PathPatternParser

internal object ModelEndpoints {
    const val MODELS = "$MODEL_API_PREFIX/" + ModelApiProbe.RESOURCE
    const val FILES = "$MODEL_API_PREFIX/v1/files"
    const val BATCHES = "$MODEL_API_PREFIX/v1/batches"
    const val MEDIA_BATCHES = "$MODEL_API_PREFIX/v1/media/batches"
    const val REALTIME = "$MODEL_API_PREFIX/v1/realtime"

    val inference = InferenceApi.entries.associateBy { MODEL_API_PREFIX + it.path }
}

/** Log only declared routes. Never copy query strings, arbitrary paths or client-supplied path variables. */
internal object TraceEndpoints {
    private val fixed = (ChatEndpoints.post.keys + MediaEndpoints.create.keys + ModelEndpoints.inference.keys +
        listOf(ModelEndpoints.MODELS, ModelEndpoints.REALTIME, ModelEndpoints.FILES, ModelEndpoints.BATCHES,
            ModelEndpoints.MEDIA_BATCHES, MediaEndpoints.TASKS, DiagnosticEndpoints.INVOKE, DiagnosticEndpoints.BASE))
        .associateWith { it.removePrefix(MODEL_API_PREFIX).removePrefix(ADMIN_API_PREFIX) }
    private val variable = listOf(
        "${ModelEndpoints.FILES}/{id}", "${ModelEndpoints.FILES}/{id}/content",
        "${ModelEndpoints.BATCHES}/{id}", "${ModelEndpoints.BATCHES}/{id}/cancel",
        "${ModelEndpoints.MEDIA_BATCHES}/{id}", "${ModelEndpoints.MEDIA_BATCHES}/{id}/items/{item}",
        "${MediaEndpoints.TASKS}/{id}", "${MediaEndpoints.VIDEO_TASKS}/{id}",
        "${ChatEndpoints.RESPONSES}/{id}", "${ChatEndpoints.RESPONSES}/{id}/input_items",
        "${ChatEndpoints.RESPONSES}/{id}/cancel", DiagnosticEndpoints.PROBE, DiagnosticEndpoints.TRIAL,
    ).associate { PathPatternParser.defaultInstance.parse(it) to it.removePrefix(MODEL_API_PREFIX).removePrefix(ADMIN_API_PREFIX) }

    fun path(requestPath: PathContainer): String? {
        val path = requestPath.value()
        fixed[path]?.let { return it }
        if (path.startsWith(ChatEndpoints.GEMINI_MODELS)) {
            val action = ChatEndpoints.geminiAction(path) ?: return null
            return ChatEndpoints.GEMINI_MODELS.removePrefix(MODEL_API_PREFIX) + "{model}:" + action.wire
        }
        if (!path.startsWith("$MODEL_API_PREFIX/") && !path.startsWith(DiagnosticEndpoints.BASE)) return null
        return variable.entries.firstOrNull { it.key.matches(requestPath) }?.value
    }
}
