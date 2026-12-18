package org.zooway.protocol.provider.bailian

import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.transport.UpstreamProxy
import java.net.URI
import org.springframework.boot.context.properties.ConfigurationProperties

internal const val DASHSCOPE_ASYNC_HEADER = "X-DashScope-Async"
internal val UpstreamEndpoint.isBailian: Boolean get() = RuntimeCatalog.Provider.isBailian(providerId)
internal val UpstreamEndpoint.isBailianQwenFlash: Boolean get() = isBailian && outboundModel == "qwen3.8-flash"

@ConfigurationProperties("protocol.bailian")
class BailianSettings(
    val enabled: Boolean = true,
    baseUrl: URI? = null,
    workspaceId: String? = null,
    val apiKeyEnv: String = "DASHSCOPE_API_KEY",
    val proxy: UpstreamProxy = UpstreamProxy(),
    val upstreamHeaders: Map<String, String> = emptyMap(),
    val upstreamHeaderGenerators: Map<String, String> = emptyMap(),
) {
    internal val origin = when {
        baseUrl != null -> baseUrl
        workspaceId.isNullOrEmpty() -> URI("https://dashscope.aliyuncs.com")
        else -> {
            require(workspaceId.length <= 63 && workspaceId.first() != '-' && workspaceId.last() != '-' &&
                workspaceId.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }) { "Invalid Beijing workspace ID" }
            URI("https://$workspaceId.cn-beijing.maas.aliyuncs.com")
        }
    }

    internal fun checkOrigin(address: URI) {
        require(address.scheme in setOf("http", "https") && address.host != null && address.rawUserInfo == null &&
            address.rawPath.orEmpty() in setOf("", "/") && address.rawQuery == null && address.rawFragment == null) {
            "Bailian base-url must be an HTTP(S) origin; the protocol supplies the API path"
        }
    }

    init {
        checkOrigin(origin)
        require(apiKeyEnv.isNotBlank()) { "Bailian requires an API key environment variable name" }
        require((upstreamHeaders.keys + upstreamHeaderGenerators.keys).none { it.equals(DASHSCOPE_ASYNC_HEADER, ignoreCase = true) }) {
            "Bailian media selects X-DashScope-Async for the requested protocol"
        }
    }

    companion object {
        const val PROVIDER = RuntimeCatalog.Provider.BAILIAN_BEIJING
        internal val chatProfiles = mapOf("openai-chat" to "bailian-chat", "openai-responses" to "bailian-responses",
            "anthropic-messages" to "bailian-messages")
    }
}
