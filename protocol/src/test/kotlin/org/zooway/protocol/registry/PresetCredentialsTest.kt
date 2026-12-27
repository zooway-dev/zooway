package org.zooway.protocol.registry

import java.net.URI
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.zooway.protocol.catalog.ProviderProtocol
import org.zooway.protocol.catalog.ProviderSettings
import org.zooway.protocol.catalog.UpstreamAuth

internal class PresetCredentialsTest {
    private fun provider(id: String, reference: String, auth: UpstreamAuth? = null): ProviderSettings {
        val chat = if (id == "google-vertex") "google-gemini" else "openai-chat"
        return ProviderSettings(id, URI("https://example.invalid"), listOf(ProviderProtocol(chat, auth = auth)), apiKeyEnv = reference)
    }

    @Test fun `only enabled static factory references are read and blank does not count as configured`() {
        val reads = mutableSetOf<String>()
        val result = presetCredentialFlags({ name ->
            reads.add(name)
            when (name) {
                "DEEPSEEK_API_KEY" -> "<fixture>"
                "MOONSHOT_API_KEY" -> "  "
                else -> null
            }
        }) { id ->
            when (id) {
                "deepseek-official" -> provider(id, "DEEPSEEK_API_KEY")
                "kimi-official" -> provider(id, "MOONSHOT_API_KEY")
                "bailian-beijing" -> provider(id, "DASHSCOPE_API_KEY")
                "volcengine-ark-beijing" -> provider(id, "OTHER_REFERENCE")
                "amazon-bedrock" -> provider(id, "AWS_BEARER_TOKEN_BEDROCK", UpstreamAuth.AWS_SIGV4)
                "google-vertex" -> provider(id, "VERTEX_API_KEY", UpstreamAuth.GOOGLE_ADC)
                "openrouter" -> null
                else -> error("Unexpected provider")
            }
        }
        assertEquals(setOf("DEEPSEEK_API_KEY", "MOONSHOT_API_KEY", "DASHSCOPE_API_KEY"), reads)
        assertEquals(mapOf("deepseek-official" to true, "kimi-official" to false, "bailian-beijing" to false,
            "volcengine-ark-beijing" to false, "amazon-bedrock" to false, "google-vertex" to false, "openrouter" to false), result)
    }

    @Test fun `bearer and google key are present without testing upstream validity`() {
        val result = presetCredentialFlags({ "<fixture>" }) { id ->
            when (id) {
                "google-vertex" -> provider(id, "VERTEX_API_KEY", UpstreamAuth.GOOGLE_KEY)
                "amazon-bedrock" -> provider(id, "AWS_BEARER_TOKEN_BEDROCK", UpstreamAuth.BEARER)
                "volcengine-ark-beijing" -> provider(id, "ARK_API_KEY")
                "openrouter" -> provider(id, "OPENROUTER_API_KEY")
                else -> null
            }
        }
        assertEquals(setOf("google-vertex", "amazon-bedrock", "volcengine-ark-beijing", "openrouter"),
            result.filterValues { it }.keys)
    }
}
