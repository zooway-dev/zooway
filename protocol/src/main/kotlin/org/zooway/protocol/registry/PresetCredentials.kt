package org.zooway.protocol.registry

import org.zooway.protocol.catalog.ProviderSettings
import org.zooway.protocol.catalog.UpstreamAuth

// This is deliberately narrower than the editable provider catalog and deployment configuration.
// A changed reference must never turn the status check into an arbitrary environment lookup.
private val presetKeyNames = mapOf(
    "deepseek-official" to "DEEPSEEK_API_KEY",
    "kimi-official" to "MOONSHOT_API_KEY",
    "bailian-beijing" to "DASHSCOPE_API_KEY",
    "volcengine-ark-beijing" to "ARK_API_KEY",
    "amazon-bedrock" to "AWS_BEARER_TOKEN_BEDROCK",
    "google-vertex" to "VERTEX_API_KEY",
    "openrouter" to "OPENROUTER_API_KEY",
)

/** Presence on this instance only. Never initialize an auth provider, open a file or contact an upstream. */
internal fun presetCredentialFlags(read: (String) -> String?, settings: (String) -> ProviderSettings?): Map<String, Boolean> =
    presetKeyNames.mapValues { (id, name) ->
        val provider = settings(id) ?: return@mapValues false
        if (provider.id != id || provider.apiKeyEnv != name) return@mapValues false
        val chat = if (id == "google-vertex") "google-gemini" else "openai-chat"
        val protocol = provider.protocols.singleOrNull { it.id == chat } ?: return@mapValues false
        when (protocol.auth) {
            null, UpstreamAuth.BEARER, UpstreamAuth.X_API_KEY, UpstreamAuth.GOOGLE_KEY -> !read(name).isNullOrBlank()
            UpstreamAuth.GOOGLE_ADC, UpstreamAuth.AWS_SIGV4, UpstreamAuth.AZURE_ENTRA, UpstreamAuth.AZURE_KEY, UpstreamAuth.NONE -> false
        }
    }
