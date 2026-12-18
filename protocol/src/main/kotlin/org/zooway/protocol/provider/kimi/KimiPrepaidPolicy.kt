package org.zooway.protocol.provider.kimi

import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.llm.validation.PrepaidChatLimit
import org.zooway.protocol.llm.validation.PrepaidChatPolicy
import org.zooway.protocol.llm.validation.RequestFormat
import org.zooway.protocol.llm.validation.RequestFormatProvider
import org.zooway.protocol.llm.validation.independentMedia
import org.springframework.stereotype.Component
import tools.jackson.databind.node.ObjectNode

@Component
internal class KimiPrepaidPolicy : PrepaidChatPolicy, RequestFormatProvider {
    override val formats = listOf(RequestFormat("kimi-inline-media") { independentMedia(it, inlineOnly = true) })
    override val priority = 1
    override fun matches(endpoint: UpstreamEndpoint, profile: String?) =
        endpoint.providerId == "kimi-official" || profile == "kimi-chat"
    override fun chatLimit(endpoint: UpstreamEndpoint, body: ObjectNode, limit: Long) = PrepaidChatLimit("max_tokens", limit)
}
