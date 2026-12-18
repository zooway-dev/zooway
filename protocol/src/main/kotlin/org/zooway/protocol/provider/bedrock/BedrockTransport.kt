package org.zooway.protocol.provider.bedrock

import org.zooway.common.catalog.ChatApi
import org.zooway.protocol.catalog.UpstreamAuth
import org.zooway.protocol.catalog.factory.ProviderConversation
import org.zooway.protocol.catalog.factory.ProviderTransportFactory
import org.springframework.stereotype.Component

@Component
internal class BedrockTransport : ProviderTransportFactory {
    override val providerId = "amazon-bedrock"
    override val manualModelDiscovery = true
    override val conversation = ProviderConversation(BEDROCK_CONVERSE, ChatApi.CHAT_COMPLETIONS,
        BedrockConverseWire, BedrockConverseClient) { auth, hasCustomRequest ->
        require(auth == UpstreamAuth.AWS_SIGV4 || auth == UpstreamAuth.BEARER) { "Converse requires SigV4 or a Bedrock API key" }
        require(!hasCustomRequest) { "Converse has its own request format and model URI" }
    }

    override fun validateInference(api: String) {
        throw IllegalArgumentException("This cloud transport does not implement $api")
    }
}
