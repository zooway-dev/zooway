package org.zooway.protocol.provider.openrouter

import org.zooway.common.catalog.InferenceApi
import org.zooway.protocol.catalog.factory.ProviderTransportFactory
import org.springframework.stereotype.Component

@Component
internal class OpenRouterTransport : ProviderTransportFactory {
    override val providerId = "openrouter"

    override fun validateInference(api: String) {
        require(api != InferenceApi.TRANSLATIONS.id) { "OpenRouter does not publish an audio translation API" }
    }
}
