package org.zooway.protocol.provider.bailian

import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.protocol.catalog.ProviderProtocol
import org.zooway.protocol.catalog.ProviderSettings
import org.zooway.protocol.catalog.factory.ProviderTransportFactory
import java.net.URI
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.stereotype.Component

@Component
@EnableConfigurationProperties(BailianSettings::class)
internal class BailianTransport(private val settings: BailianSettings) : ProviderTransportFactory {
    override val providerId = BailianSettings.PROVIDER
    override val staticProxy = settings.proxy.takeIf { settings.enabled }
    override fun probeRegion(host: String) = when (host) {
        "dashscope.aliyuncs.com" -> "cn-beijing"
        "dashscope-intl.aliyuncs.com" -> "ap-southeast-1"
        "cn-hongkong.dashscope.aliyuncs.com" -> "cn-hongkong"
        "dashscope-us.aliyuncs.com" -> "us-east-1"
        else -> host.takeIf { it.endsWith(".maas.aliyuncs.com") }
            ?.removeSuffix(".maas.aliyuncs.com")?.substringAfterLast('.')
            ?.takeIf { it in setOf("cn-beijing", "ap-southeast-1", "cn-hongkong", "ap-northeast-1", "eu-central-1", "us-east-1") }
    }

    override fun matches(id: String) = RuntimeCatalog.Provider.isBailian(id)
    override fun settings(id: String, origin: URI?, configured: ProviderSettings?) =
        settings.takeIf { it.enabled }?.transport(origin, id)
}

internal fun BailianSettings.transport(baseUrl: URI?, providerId: String = BailianSettings.PROVIDER): ProviderSettings {
    val defaultProvider = providerId == BailianSettings.PROVIDER
    val address = baseUrl ?: if (defaultProvider) origin else error("Configure a separate API host for this Bailian provider")
    checkOrigin(address)
    val protocols = ChatApi.entries.filter { it.profile in BailianSettings.chatProfiles }.map { api ->
        val path = if (api == ChatApi.MESSAGES) "/apps/anthropic" else "/compatible-mode/v1"
        val format = BailianSettings.chatProfiles.getValue(api.profile)
        ProviderProtocol(api.profile, address.resolve(path), format, format, requestStreamUsage = api == ChatApi.CHAT_COMPLETIONS)
    }
    // Deployment credentials, headers and proxy belong to the original Beijing provider only.
    if (!defaultProvider) return ProviderSettings(providerId, address, protocols)
    return ProviderSettings(providerId, address, protocols, proxy = proxy, upstreamHeaders = upstreamHeaders,
        upstreamHeaderGenerators = upstreamHeaderGenerators, apiKeyEnv = apiKeyEnv)
}
