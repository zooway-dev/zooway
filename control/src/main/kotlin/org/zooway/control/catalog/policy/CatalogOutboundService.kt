package org.zooway.control.catalog.policy

import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.control.catalog.CatalogRevisionManager
import org.zooway.control.catalog.ModelCatalogRepo
import org.zooway.control.catalog.catalogId
import org.zooway.control.catalog.runtime.RuntimeCatalogQuery
import org.zooway.control.http.badInput
import org.zooway.control.http.missing
import org.springframework.stereotype.Service
import tools.jackson.databind.node.ObjectNode

@Service
internal class CatalogOutboundService(
    private val query: RuntimeCatalogQuery,
    private val revisions: CatalogRevisionManager,
    private val repo: ModelCatalogRepo,
) {
    fun security(): IsolationInput {
        val value = query.isolation()
        return IsolationInput(value.defaultUserAgent(), passthroughAnthropicBeta = value.passthroughAnthropicBeta(),
            hideProviderInErrors = value.hideProviderInErrors(), extraBlockedUpstreamHeaders = value.extraBlockedUpstreamHeaders())
    }

    fun security(value: IsolationInput) {
        if (!value.rebuildCleanHeaders || !value.stripInternalBusinessHeaders || !value.rewriteResponseModelToPublic)
            badInput("Clean provider headers, private header removal and public model rendering are required")
        if (!safeValue(value.defaultUserAgent) || value.extraBlockedUpstreamHeaders.size > 64 ||
            value.extraBlockedUpstreamHeaders.any { !headerName(it) || it.lowercase() in reserved }) badInput("Invalid header policy")
        val policy = RuntimeCatalog.Isolation(value.defaultUserAgent, value.passthroughAnthropicBeta,
            value.hideProviderInErrors, value.extraBlockedUpstreamHeaders.distinctBy(String::lowercase))
        revisions.change {
            repo.writeIsolation(policy)
            repo.audit("catalog.outbound_security_updated", "outbound_security", "global", mapOf(
                "hideProviderInErrors" to policy.hideProviderInErrors(),
                "passthroughAnthropicBeta" to policy.passthroughAnthropicBeta(),
                "blockedHeaderCount" to policy.extraBlockedUpstreamHeaders().size))
        }
    }

    fun transport(kind: String, id: String, value: ObjectNode, expectedRevision: Long? = null) {
        val provider = when (kind) { "providers" -> true; "endpoints" -> false; else -> missing() }
        val body = verifyTransport(value)
        val target = catalogId(id)
        revisions.change(expectedRevision) {
            repo.writeTransport(provider, target, body)
            repo.audit("catalog.outbound_transport_updated", if (provider) "provider" else "endpoint", target, mapOf(
                "headerCount" to body.upstreamHeaders().orEmpty().size,
                "generatorCount" to body.upstreamHeaderGenerators().orEmpty().size,
                "proxyType" to body.proxy()?.type(),
                "rewriteChanged" to (body.rewrite() != null),
                "bodyRules" to body.rewrite()?.body()?.mapValues { it.value.size },
                "requestHeaders" to body.rewrite()?.requestHeaders()?.size,
                "responseHeaders" to body.rewrite()?.responseHeaders()?.size))
        }
    }

    fun transform(id: String, body: RuntimeCatalog.Compat) {
        val strip = body.stripFields().orEmpty().distinct()
        val rules = body.rewriteRules().orEmpty().distinct()
        if (!strippable.containsAll(strip) || !rewrites.containsAll(rules)) badInput("Unsupported compatibility rule")
        if ("response_format" in strip && "response_format" in rules) badInput("Cannot remove and rewrite response_format")
        val selected = RuntimeCatalog.Compat(strip, rules, body.hideUnrequestedUsageFrame())
        revisions.change {
            repo.writeCompat(id, selected)
            repo.audit("catalog.compat_updated", "endpoint", id, mapOf(
                "stripFields" to strip, "rewriteRules" to rules, "hideUnrequestedUsageFrame" to body.hideUnrequestedUsageFrame()))
        }
    }
}
