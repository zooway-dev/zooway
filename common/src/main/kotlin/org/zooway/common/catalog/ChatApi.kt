package org.zooway.common.catalog

enum class ChatApi(val path: String, val profile: String) {
    CHAT_COMPLETIONS("chat/completions", "openai-chat"),
    RESPONSES("responses", "openai-responses"),
    MESSAGES("messages", "anthropic-messages"),
    SYSTEM_ONE("systemone", "ark-system-one"),
    GEMINI("gemini", "google-gemini");

    val topLevelOutputLimit: String? get() = when (this) {
        CHAT_COMPLETIONS, MESSAGES -> "max_tokens"
        RESPONSES -> "max_output_tokens"
        GEMINI, SYSTEM_ONE -> null
    }
}
