package org.zooway.protocol.provider.ark

import org.zooway.protocol.catalog.ProviderProtocol
import org.zooway.protocol.catalog.ProviderSettings
import org.zooway.protocol.catalog.factory.ProviderTransportFactory
import java.net.URI
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.stereotype.Component

@Component
@EnableConfigurationProperties(ArkSettings::class)
internal class ArkTransport(private val settings: ArkSettings) : ProviderTransportFactory {
    override val providerId = ArkSettings.PROVIDER
    override val staticProxy = settings.proxy.takeIf { settings.enabled }
    override fun probeRegion(host: String) = if (host == "ark.cn-beijing.volces.com") "cn-beijing" else null
    override fun settings(id: String, origin: URI?, configured: ProviderSettings?) =
        settings.takeIf { it.enabled }?.transport(origin ?: settings.baseUrl)
}

private fun ArkSettings.transport(origin: URI): ProviderSettings {
    val protocols = listOf(
        ProviderProtocol("openai-chat", origin.resolve("/api/v3"), "openai-chat", "ark-chat", requestStreamUsage = true),
        ProviderProtocol("openai-responses", origin.resolve("/api/v3"), requestProfile = "ark-responses"),
        ProviderProtocol("anthropic-messages", origin.resolve("/api/compatible"), requestProfile = "ark-messages"),
        ProviderProtocol("ark-system-one", origin.resolve("/api/v1")),
    )
    return ProviderSettings(ArkSettings.PROVIDER, origin, protocols, proxy = proxy, upstreamHeaders = upstreamHeaders,
        upstreamHeaderGenerators = upstreamHeaderGenerators, apiKeyEnv = apiKeyEnv)
}
