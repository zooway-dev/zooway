package org.zooway.protocol.provider.azure

import org.zooway.common.catalog.AzureBinding
import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.protocol.catalog.ProviderProtocol
import org.zooway.protocol.catalog.ProviderSettings
import org.zooway.protocol.catalog.UpstreamAuth
import org.zooway.protocol.catalog.factory.ProviderTransportFactory
import org.zooway.protocol.llm.transport.ChatExecution
import org.zooway.protocol.llm.transport.ChatWire
import org.zooway.protocol.llm.transport.PreparedChatRequest
import java.net.URI
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.http.HttpHeaders
import org.springframework.stereotype.Component
import org.springframework.web.util.UriComponentsBuilder
import tools.jackson.databind.node.ObjectNode

@Component
@EnableConfigurationProperties(AzureSettings::class)
internal class AzureTransport(private val settings: AzureSettings, private val signer: AzureAuth) : ProviderTransportFactory {
    override val providerId = AzureBinding.MODE
    override val catalogMode = AzureBinding.MODE
    override val manualModelDiscovery = true
    override fun identities(host: String) = settings.identities.filter { it.host == host }.map { it.alias }
    override fun installed(catalog: RuntimeCatalog) = signer.retain(catalog)

    override fun catalogSettings(id: String, origin: URI, auth: RuntimeCatalog.ProviderAuth): ProviderSettings {
        require(auth.mode() == catalogMode && auth.validFor(id) && AzureBinding.validOrigin(origin)) { "Invalid Azure configuration" }
        val method = if (auth.azure().identity().isEmpty()) UpstreamAuth.AZURE_KEY else UpstreamAuth.AZURE_ENTRA
        val protocols = ChatApi.entries.filter { auth.azure().supports(it.profile) }
            .map { ProviderProtocol(it.profile, auth = method, requestStreamUsage = false) }
        return ProviderSettings(id, origin, protocols)
    }

    override fun wire(id: String, api: ChatApi, auth: UpstreamAuth) =
        if (auth == UpstreamAuth.AZURE_KEY || auth == UpstreamAuth.AZURE_ENTRA) AzureChatWire else null
}

internal object AzureChatWire : ChatWire {
    private val privateFields = setOf("prompt_filter_results", "prompt_annotations", "content_filter_results",
        "content_filter_result", "content_filter_offsets", "content_filter_raw")

    // Only provider-owned metadata. Never walk user JSON, tool arguments or model-generated text.
    override val sanitizeReply: (ObjectNode) -> Boolean = { body ->
        val response = body.get("response") as? ObjectNode ?: body
        var removed = redact(body)
        if (response !== body && redact(response)) removed = true
        for (choice in response.path("choices")) if (choice is ObjectNode && redact(choice)) removed = true
        removed
    }

    private fun redact(node: ObjectNode): Boolean {
        if (privateFields.none(node::has)) return false
        node.remove(privateFields)
        return true
    }

    override fun prepare(body: ObjectNode, headers: HttpHeaders, execution: ChatExecution, defaultPath: String): PreparedChatRequest {
        val endpoint = execution.endpoint
        val binding = requireNotNull(endpoint.azure)
        require(AzureBinding.validOrigin(endpoint.baseUrl) && AzureBinding.validName(endpoint.model) &&
            endpoint.requestPath == null && endpoint.providerEndpointId.isNullOrEmpty() && binding.valid())
        val path = UriComponentsBuilder.fromUri(endpoint.baseUrl)
        if (binding.version() == AzureBinding.CLASSIC) {
            require(defaultPath == "/chat/completions")
            body.remove("model")
            path.pathSegment("openai", "deployments", endpoint.model, "chat", "completions").queryParam("api-version", AzureBinding.CLASSIC)
        } else {
            require(defaultPath == "/chat/completions" || defaultPath == "/responses")
            body.put("model", endpoint.model)
            path.path("/openai/v1").path(defaultPath)
        }
        return PreparedChatRequest(path.build().encode().toUri(), body.path("stream").asBoolean(false))
    }
}
