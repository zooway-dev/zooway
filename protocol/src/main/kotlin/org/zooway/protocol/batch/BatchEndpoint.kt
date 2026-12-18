package org.zooway.protocol.batch

import org.zooway.common.catalog.ChatApi
import org.zooway.common.delegation.PREPAID_MAX_OUTPUT_HEADER
import org.zooway.protocol.llm.ChatRoute
import org.springframework.http.HttpHeaders
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.node.ObjectNode

internal fun interface BatchEndpointLookup {
    fun batch(id: String, existing: Boolean): BatchEndpoint?
}

internal class BatchEndpoint(val chat: ChatRoute, private val maximumOutputTokens: Long?,
                             val provider: BatchProviderAdapter = StandardBatchAdapter) {
    /** Postpaid files may contain vision or provider-side tools. Only bounded text rows qualify for a hold. */
    internal fun boundOutput(body: ObjectNode): Long? {
        val maximum = maximumOutputTokens?.takeIf { it > 0 } ?: return null
        val checked = body.deepCopy()
        provider.prepareOutputCheck(checked)
        val headers = HttpHeaders().apply { set(PREPAID_MAX_OUTPUT_HEADER, maximum.toString()) }
        try { chat.profiles.preparePrepaid(checked, ChatApi.CHAT_COMPLETIONS, headers, chat.endpoint.id) }
        catch (_: ResponseStatusException) { return null }
        val cap = (checked.get("max_tokens") ?: checked.get("max_completion_tokens")).longValue()
        body.remove("max_completion_tokens")
        body.put("max_tokens", cap)
        return cap
    }
}
