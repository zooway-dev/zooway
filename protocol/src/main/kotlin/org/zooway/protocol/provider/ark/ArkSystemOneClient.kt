package org.zooway.protocol.provider.ark

import org.zooway.common.catalog.ChatApi
import org.zooway.protocol.llm.transport.NativeChatClient
import org.zooway.protocol.llm.transport.NativeChatExchange
import org.zooway.protocol.llm.usage.ChatUsageLog
import org.springframework.http.HttpHeaders
import org.springframework.stereotype.Component
import tools.jackson.databind.node.ObjectNode

@Component
internal class ArkSystemOneClient(transport: NativeChatExchange) :
    NativeChatClient("ark-system-one", ChatApi.SYSTEM_ONE, "/systemone", transport) {
    override fun setProtocolHeaders(outgoing: HttpHeaders, incoming: HttpHeaders) = outgoing.set("ark-beta-systemone-api", "true")

    // Synchronous only. Validation rejects stream=true and transport rejects a successful SSE response.
    override fun eventObserver(record: ChatUsageLog): (String?, ObjectNode?) -> String? = { _, _ -> null }
    override fun eventModelOwner(type: String?, body: ObjectNode, writingPublic: Boolean): ObjectNode? = null
}
