package org.zooway.common.catalog.rewrite

import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.RuntimeCatalog.Transport

const val REWRITE_REVISION_HEADER = "X-Gateway-Rewrite-Revision"

class AttemptRewrite(
    val body: BodyRewrites?, val headers: HeaderRewrites?, val values: RewriteValues, val maxOutputTokens: Long?,
)

/** Bind to the actual wire API, not the public API from which the request may be converted. */
class RewritePlan private constructor(val body: BodyRewrites?, val headers: HeaderRewrites?) {
    companion object {
        val protocols = listOf(ChatApi.CHAT_COMPLETIONS, ChatApi.RESPONSES, ChatApi.MESSAGES, ChatApi.GEMINI)

        fun compile(api: ChatApi, provider: Transport?, endpoint: Transport?, blocked: Set<String> = emptySet(),
                    configured: Set<String> = emptySet()): RewritePlan? {
            val defaults = provider?.rewrite()
            val local = endpoint?.rewrite()
            if (defaults == null && local == null || api !in protocols) return null
            val rules = local?.body()?.get(api.profile) ?: defaults?.body()?.get(api.profile)
            val body = BodyRewrites.compile(api, rules.orEmpty())
            val headers = compileHeaders(provider, endpoint, blocked, configured)
            return if (body == null && headers == null) null else RewritePlan(body, headers)
        }

        fun compileHeaders(provider: Transport?, endpoint: Transport?, blocked: Set<String>,
                           configured: Set<String> = emptySet()): HeaderRewrites? {
            val defaults = provider?.rewrite()
            val local = endpoint?.rewrite()
            val request = local?.requestHeaders() ?: defaults?.requestHeaders()
            val response = local?.responseHeaders() ?: defaults?.responseHeaders()
            if (request.isNullOrEmpty() && response.isNullOrEmpty()) return null
            val occupied = buildSet {
                addAll(configured)
                for (source in listOfNotNull(provider, endpoint)) {
                    addAll(source.upstreamHeaders().orEmpty().keys)
                    addAll(source.upstreamHeaderGenerators().orEmpty().keys)
                }
            }
            return HeaderRewrites.compile(request.orEmpty(), response.orEmpty(), blocked,
                provider?.providerAuth()?.header(), occupied)
        }
    }
}
