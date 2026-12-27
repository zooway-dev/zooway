package org.zooway.protocol.catalog

import org.zooway.protocol.transport.OutboundHeaders
import org.zooway.protocol.transport.UpstreamProxy
import java.net.URI

class ProviderSettings(
    val id: String,
    val baseUrl: URI,
    val protocols: List<ProviderProtocol>,
    val endpoints: List<EndpointSettings> = emptyList(),
    val proxy: UpstreamProxy = UpstreamProxy(),
    upstreamHeaders: Map<String, String> = emptyMap(),
    upstreamHeaderGenerators: Map<String, String> = emptyMap(),
    val apiKeyEnv: String? = null,
) {
    internal val headers = OutboundHeaders.compile(id, upstreamHeaders, upstreamHeaderGenerators)

    init {
        require(id.isNotBlank() && id.none(Char::isWhitespace)) { "Invalid provider ID" }
        require(protocols.isNotEmpty()) { "Provider '$id' needs transport protocols" }
        require(protocols.none { it.auth == UpstreamAuth.NONE } && endpoints.none { it.auth == UpstreamAuth.NONE }) {
            "Unauthenticated access requires an explicit custom provider in the catalog"
        }
        requireBaseUrl(baseUrl, id)
        protocols.forEach { it.baseUrl?.let { url -> requireBaseUrl(url, id) } }
    }
}

enum class UpstreamAuth { BEARER, X_API_KEY, GOOGLE_KEY, GOOGLE_ADC, AWS_SIGV4, AZURE_KEY, AZURE_ENTRA, NONE }

class ProviderProtocol(
    val id: String, val baseUrl: URI? = null, val usageFormat: String? = null, val requestProfile: String? = null,
    val auth: UpstreamAuth? = null, val requestStreamUsage: Boolean? = null, val requestPath: String? = null,
) {
    init {
        if (requestPath != null) {
            val path = URI.create(requestPath)
            require(requestPath.startsWith('/') && path.rawPath == requestPath && path.normalize() == path) {
                "Expected a fixed protocol resource path"
            }
        }
    }
}

class EndpointSettings(
    val id: String,
    val proxy: UpstreamProxy? = null,
    upstreamHeaders: Map<String, String> = emptyMap(),
    upstreamHeaderGenerators: Map<String, String> = emptyMap(),
    val auth: UpstreamAuth? = null,
) {
    internal val headers = OutboundHeaders.compile(id, upstreamHeaders, upstreamHeaderGenerators)

    init {
        require(id.isNotBlank()) { "An endpoint transport override needs an ID" }
    }
}

private fun requireBaseUrl(url: URI, id: String) {
    require(url.scheme in setOf("http", "https") && url.host != null &&
        url.rawUserInfo == null && url.rawQuery == null && url.rawFragment == null) {
        "Base URL for provider '$id' must be an HTTP(S) origin with an optional path"
    }
}
