package org.zooway.common.catalog

import org.zooway.common.credentials.CredentialKeyring
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.net.URI

class AzureBindingTest {
    private val origin = "https://resource.openai.azure.com"
    private val classic = "/openai/deployments/sales-4.1_n/chat/completions"

    @Test fun acceptsOnlyUnambiguousPublicOriginsAndSupportedPaths() {
        for (base in listOf(origin, "https://resource.services.ai.azure.com")) {
            assertTrue(AzureBinding.validOrigin(URI.create(base)))
            assertEquals(AzureBinding.Address(base, null, null), AzureBinding.Address.parse("$base/"))
            for (path in listOf("", "/", "/chat/completions", "/responses")) {
                assertEquals(AzureBinding.Address(base, "v1", null), AzureBinding.Address.parse("$base/openai/v1$path"))
            }
            for (query in listOf("", "?api-version=2024-10-21")) {
                assertEquals(AzureBinding.Address(base, AzureBinding.CLASSIC, "sales-4.1_n"),
                    AzureBinding.Address.parse(base + classic + query))
            }
        }
        for (bad in listOf("http://resource.openai.azure.com", "$origin:443", "$origin.evil.example", "https://bad@resource.openai.azure.com",
            "https://user@resource.services.ai.azure.com", "https://one.two.openai.azure.com", "https://-x.openai.azure.com",
            "$origin//", "$origin/openai/v1/../v1", "$origin/models", "$origin/openai/v1?api-version=2024-10-21", "$origin#",
            "$origin$classic?api-version=preview", "$origin$classic?api-version=2024-10-21&other=x",
            "$origin/openai/deployments/name%2Fpath/chat/completions", "$origin/openai/deployments/../chat/completions",
            "$origin/openai/deployments/" + "a".repeat(8192) + "/chat/completions")) {
            assertThrows(IllegalArgumentException::class.java) { AzureBinding.Address.parse(bad) }
        }
    }

    @Test fun transportMustBeExplicitAndCannotReplaceExistingProviderAuthentication() {
        val binding = AzureBinding("v1", "service")
        val auth = RuntimeCatalog.ProviderAuth("azure", null, binding)
        val json = JsonMapper.builder().build()
        assertEquals(auth, json.readValue(json.writeValueAsBytes(auth), RuntimeCatalog.ProviderAuth::class.java))
        assertTrue(auth.validFor("provider-any"))
        assertFalse(auth.validFor("deepseek-official"))
        assertFalse(RuntimeCatalog.ProviderAuth("header", "token", binding).validFor("provider-any"))
        assertFalse(RuntimeCatalog.ProviderAuth("azure", "token", binding).validFor("provider-any"))
        assertFalse(RuntimeCatalog.ProviderAuth("azure", null, null).validFor("provider-any"))
        assertFalse(AzureBinding(AzureBinding.CLASSIC, "").supports("openai-responses"))
        assertTrue(binding.supports("openai-responses"))
        assertFalse(binding.supports("anthropic-messages"))
        assertTrue(CredentialKeyring.isReservedReference("zooway-azure-secret-app"))
        assertTrue(CredentialKeyring.isReservedReference("protocol.azure.identities"))
        assertFalse(CredentialKeyring.isReservedReference("AZURE_OPENAI_API_KEY"))
    }
}
