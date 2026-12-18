package org.zooway.protocol.provider.ark

import org.zooway.protocol.transport.UpstreamProxy
import java.net.URI
import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("protocol.ark")
class ArkSettings(
    val enabled: Boolean = true,
    val baseUrl: URI = URI("https://ark.cn-beijing.volces.com"),
    val apiKeyEnv: String = "ARK_API_KEY",
    val proxy: UpstreamProxy = UpstreamProxy(),
    val upstreamHeaders: Map<String, String> = emptyMap(),
    val upstreamHeaderGenerators: Map<String, String> = emptyMap(),
) {
    init {
        require(baseUrl.scheme in setOf("http", "https") && baseUrl.host != null && baseUrl.rawUserInfo == null &&
            baseUrl.rawPath.orEmpty() in setOf("", "/") && baseUrl.rawQuery == null && baseUrl.rawFragment == null) {
            "Ark base-url must be an HTTP(S) origin"
        }
        require(apiKeyEnv.isNotBlank()) { "Invalid Ark API key environment name" }
        require((upstreamHeaders.keys + upstreamHeaderGenerators.keys).none { it.equals("ark-beta-systemone-api", true) }) {
            "System One sets its own beta header"
        }
    }

    companion object {
        const val PROVIDER = "volcengine-ark-beijing"
    }
}
