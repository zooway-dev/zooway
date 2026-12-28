package org.zooway.control.catalog

import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.common.catalog.rewrite.RewritePlan
import org.zooway.control.config.MODEL_KEY_HEADER_NAMES
import org.zooway.control.http.badInput
import org.zooway.control.http.validationMessage
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowCallbackHandler

/** Null values in the patch are explicit removals. Missing request fields never enter the patch. */
internal fun transportPatch(input: RuntimeCatalog.Transport): Map<String, Any?> = buildMap {
    input.upstreamHeaders()?.let { put("upstreamHeaders", it) }
    input.upstreamHeaderGenerators()?.let { put("upstreamHeaderGenerators", it) }
    input.proxy()?.let { put("proxy", it.takeUnless { proxy -> proxy.type() == "inherit" }) }
    input.usageFormat()?.let { put("usageFormat", it.takeIf(String::isNotEmpty)) }
    input.forbiddenRules()?.let { put("forbiddenRules", it) }
    input.rewrite()?.let {
        val inherit = it.body().isNullOrEmpty() && it.requestHeaders() == null && it.responseHeaders() == null
        put("rewrite", it.takeUnless { inherit })
    }
}

// The catalog revision row is held. Check either edit order, including provider defaults colliding
// with an endpoint's older headers and credentials added after the rules were configured.
internal fun JdbcTemplate.checkRewriteBindings(scope: String, ids: List<String>) {
    var blocked: Set<String>? = null
    val checked = mutableMapOf<String, RuntimeCatalog.Transport>()
    query("""SELECT p.id,p.outbound,e.outbound,e.protocols,g.outbound_security,k.key_headers
        FROM catalog_provider p LEFT JOIN catalog_endpoint e ON e.provider_id=p.id AND NOT e.deleted
        CROSS JOIN catalog_global_policy g CROSS JOIN ($MODEL_KEY_HEADER_NAMES) k
        WHERE g.id=1 AND NOT p.deleted $scope
        AND (jsonb_exists(p.outbound,'rewrite') OR jsonb_exists(e.outbound,'rewrite'))""",
        RowCallbackHandler { row ->
            val denied = blocked ?: (catalogJson.readValue(row.getString(5), RuntimeCatalog.Isolation::class.java)
                .extraBlockedUpstreamHeaders().orEmpty() + catalogProtocols(row.getArray(6))).toSet().also { blocked = it }
            val provider = checked.getOrPut(row.getString(1)) {
                val defaults = catalogJson.readValue(row.getString(2), RuntimeCatalog.Transport::class.java)
                verifyHeaders(defaults, null, denied)
                defaults
            }
            val endpoint = row.getString(3)?.let { catalogJson.readValue(it, RuntimeCatalog.Transport::class.java) }
            if (endpoint != null) {
                val groups = endpoint.rewrite()?.body().orEmpty().keys
                if (groups.isNotEmpty() && !catalogProtocols(row.getArray(4)).containsAll(groups))
                    badInput(validationMessage("400.catalog.rewriteProtocol"))
                verifyHeaders(provider, endpoint, denied)
            }
        }, *ids.toTypedArray())
}

private fun verifyHeaders(provider: RuntimeCatalog.Transport, endpoint: RuntimeCatalog.Transport?, blocked: Set<String>) {
    try {
        RewritePlan.compileHeaders(provider, endpoint, blocked)
    } catch (_: IllegalArgumentException) {
        badInput(validationMessage("400.catalog.rewriteHeaders"))
    }
}
