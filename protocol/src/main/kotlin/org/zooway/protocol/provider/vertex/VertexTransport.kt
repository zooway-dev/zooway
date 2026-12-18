package org.zooway.protocol.provider.vertex

import org.zooway.common.catalog.ChatApi
import org.zooway.protocol.catalog.UpstreamAuth
import org.zooway.protocol.catalog.factory.ProviderTransportFactory
import org.zooway.protocol.llm.transport.ChatWire
import java.net.URI
import org.springframework.stereotype.Component
import org.springframework.web.util.UriComponentsBuilder

@Component
internal class VertexTransport : ProviderTransportFactory {
    override val providerId = "google-vertex"
    override val manualModelDiscovery = true
    override fun validateInference(api: String) {
        throw IllegalArgumentException("This cloud transport does not implement $api")
    }

    override fun wire(id: String, api: ChatApi, auth: UpstreamAuth): ChatWire? = when {
        api == ChatApi.MESSAGES && auth == UpstreamAuth.GOOGLE_ADC -> VertexClaudeWire
        api == ChatApi.GEMINI && (auth == UpstreamAuth.GOOGLE_ADC || matches(id)) -> VertexGeminiWire
        else -> null
    }
}

private const val GLOBAL_HOST = "aiplatform.googleapis.com"
private const val REGION_SUFFIX = "-aiplatform.googleapis.com"

private fun segment(value: String) = value.isNotEmpty() && value.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }

internal fun isVertexHost(host: String) = host == GLOBAL_HOST || (host.endsWith(REGION_SUFFIX) && segment(host.removeSuffix(REGION_SUFFIX)))

internal fun vertexProjectBase(base: URI, project: String? = System.getenv("GOOGLE_CLOUD_PROJECT"),
                               location: String? = System.getenv("GOOGLE_CLOUD_LOCATION"), publisher: String = "google"): URI {
    val host = requireNotNull(base.host) { "Missing Vertex host" }.lowercase()
    require(base.scheme in setOf("https", "http") && base.rawUserInfo == null && base.rawQuery == null && base.rawFragment == null) {
        "Invalid Vertex base URL"
    }
    val path = base.path.trimEnd('/')
    val marker = "/v1/projects/"
    val fullPath = marker in path
    val parts = if (fullPath) path.substringAfter(marker).split('/') else emptyList()
    require(publisher in setOf("google", "anthropic"))
    if (fullPath) require(parts.size == 5 && parts[1] == "locations" && parts[3] == "publishers" && parts[4] in setOf("google","anthropic")) {
        "Invalid Vertex project resource path"
    }
    val regionalHost = host.takeIf { it.endsWith(REGION_SUFFIX) && isVertexHost(it) }?.removeSuffix(REGION_SUFFIX)
    val selectedProject = parts.firstOrNull() ?: project.orEmpty()
    val region = parts.getOrNull(2) ?: location ?: regionalHost ?: "global"
    require(segment(selectedProject) && segment(region)) { "Vertex ADC requires a project ID or number and a valid location" }
    require(regionalHost == null || regionalHost == region) { "Vertex hostname and resource location disagree" }
    val origin = if (host == GLOBAL_HOST && region != "global") region + REGION_SUFFIX else host
    val prefix = if (fullPath) path.substringBefore(marker) else path.removeSuffix("/publishers/google").removeSuffix("/publishers/anthropic").removeSuffix("/v1")
    return UriComponentsBuilder.fromUri(base).host(origin).replacePath(prefix)
        .pathSegment("v1", "projects", selectedProject, "locations", region, "publishers", publisher).build().toUri()
}
