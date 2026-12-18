package org.zooway.gateway.api.paths

import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.GeminiAction
import org.zooway.common.config.MODEL_API_PREFIX
import org.zooway.common.config.PORTAL_API_PREFIX

/** The POST paths registered by ChatRoutes and identified before route matching for authentication and tracing. */
internal object ChatEndpoints {
    const val PLAYGROUND = "$PORTAL_API_PREFIX/account/teams/{team}/playground/{*target}"
    const val CHAT_COMPLETIONS = "$MODEL_API_PREFIX/v1/chat/completions"
    const val GEMINI_MODELS = "$MODEL_API_PREFIX/v1beta/models/"
    const val RESPONSES = "$MODEL_API_PREFIX/v1/responses"

    val post = ChatApi.entries.associateBy { api ->
        when (api) {
            ChatApi.CHAT_COMPLETIONS -> CHAT_COMPLETIONS
            ChatApi.RESPONSES -> RESPONSES
            ChatApi.MESSAGES -> "$MODEL_API_PREFIX/v1/messages"
            ChatApi.SYSTEM_ONE -> "$MODEL_API_PREFIX/api/v1/systemone"
            ChatApi.GEMINI -> "${GEMINI_MODELS}{operation}"
        }
    }

    /** Only generation routes can be reached with the portal's one-use loopback credential. */
    fun playgroundPath(rawPath: String): String? {
        val path = "$MODEL_API_PREFIX/" + rawPath.substringAfter("/playground/", "")
        return when {
            post[path] in setOf(ChatApi.CHAT_COMPLETIONS, ChatApi.RESPONSES, ChatApi.MESSAGES) -> path
            geminiAction(path) in setOf(GeminiAction.GENERATE, GeminiAction.STREAM) -> path
            else -> null
        }
    }

    fun identify(path: String): ChatApi? = when {
        geminiAction(path) != null -> ChatApi.GEMINI
        path.startsWith("$RESPONSES/") -> ChatApi.RESPONSES
        else -> post[path]?.takeUnless { it == ChatApi.GEMINI }
    }

    fun geminiAction(path: String): GeminiAction? {
        if (!path.startsWith(GEMINI_MODELS)) return null
        val segment = path.substring(GEMINI_MODELS.length)
        val colon = segment.lastIndexOf(':')
        if (colon <= 0 || '/' in segment || ';' in segment) return null
        return GeminiAction.entries.firstOrNull { it.wire == segment.substring(colon + 1) }
    }
}
