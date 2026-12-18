package org.zooway.control.catalog

internal val convertibleChatProtocols = setOf("openai-chat", "openai-responses", "anthropic-messages", "google-gemini")
internal const val BEDROCK_CONVERSE = "bedrock-converse"

internal fun inboundProtocols(native: Set<String>, conversions: Map<String, String>) =
    (native - BEDROCK_CONVERSE) + conversions.keys

internal data class EndpointConfig(
    val providerId: String, val modelId: String, val protocols: Set<String>, val enabled: Boolean,
    val upstreamModel: String?, val providerEndpointId: String?, val profile: String?, val requestProfiles: Map<String,String>,
    val requestStreamUsage: Boolean?, val apiKeyEnv: String?, val protocolConversions: Map<String,String>,
    val capabilitySupport: Map<String,Map<String,Boolean>>,
) {
    fun supported() = inboundProtocols(protocols, protocolConversions)
}

internal data class SavedEndpoint(val config: EndpointConfig, val deleted: Boolean, val retiredProtocols: Set<String>, val approved: Set<String>) {
    fun stillApproved(next: EndpointConfig): Set<String> {
        if (deleted || !config.enabled || !next.enabled) return emptySet()
        if (config.copy(protocols = next.protocols, requestProfiles = next.requestProfiles, protocolConversions = next.protocolConversions) != next) return emptySet()
        return approved.filterTo(mutableSetOf()) { api ->
            val native = next.protocolConversions[api] ?: api
            api in next.supported() && config.protocolConversions[api] == next.protocolConversions[api] &&
                config.requestProfiles[native] == next.requestProfiles[native]
        }
    }
}
