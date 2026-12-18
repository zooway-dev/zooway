package org.zooway.gateway.routing

import org.zooway.common.catalog.CatalogConsumer
import org.zooway.common.access.AccessSnapshot
import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.gateway.config.GatewaySettings
import org.zooway.gateway.http.GatewayAdmissionFailure
import org.springframework.stereotype.Component
import org.springframework.web.util.UriUtils

@Component
class GatewayModels(
    private val routing: GatewaySettings,
) : CatalogConsumer {
    private data class Routes(val models: Map<String, PublicModel>, val endpoints: Map<String, Set<String>>)
    @Volatile private var routes: Routes? = null
    internal val loaded: Boolean get() = routes != null
    private fun current() = routes ?: throw GatewayAdmissionFailure("model_catalog", "not_loaded", "Model catalog unavailable")

    val byName: Map<String, PublicModel> get() = current().models
    fun endpointsFor(apis: Set<String>): Set<String> =
        current().endpoints.filterValues { supported -> supported.any { it in apis } }.keys

    override fun prepare(catalog: RuntimeCatalog): () -> Unit {
        val promptRules = catalog.systemPromptPrefixes().associate { rule ->
            (rule.scope() to rule.target()) to SelectedSystemPrompt(rule.version().toString(), rule.prefix().toByteArray(Charsets.UTF_8).size + 2)
        }
        val endpoints = catalog.endpoints().filter { endpoint ->
            val provider = endpoint.providerId()
            routing.providerEnabled[provider] != false && (routing.bailianEnabled || !RuntimeCatalog.Provider.isBailian(provider))
        }.associateBy { it.id() }
        val models = buildMap {
            for (publication in catalog.publications()) {
                val name = publication.publicModel()
                if (routing.chatModel.isNotEmpty() && name != routing.chatModel) continue
                val byApi = publishedRoutes(publication, endpoints)
                if (byApi.isEmpty()) continue
                val native = byApi.mapValues { (api, candidates) -> candidates.filter { api in endpoints.getValue(it).protocols() } }
                val denied = byApi.mapValues { (api, ids) -> ids.associateWith { id ->
                    blockedFeatures(api, endpoints.getValue(id), catalog.outbound()?.transforms()?.get(id))
                } }
                // One catalog model backs every route, even when suppliers use different wire names.
                // Retain the previous default grants independently of the new maximum output sizes.
                val defaultOutput = when (publication.modelId()) {
                    "deepseek-flash" -> 8192L
                    "qwen3.8-flash" -> 16384L
                    else -> null
                }
                put(name, PublicModel(name, byApi, catalog.chatFailover(), native, denied, promptRules, defaultOutput))
            }
        }
        val next = Routes(models, endpoints.mapValues { it.value.taskProtocols() })
        return { routes = next }
    }

    private fun publishedRoutes(publication: RuntimeCatalog.Publication, endpoints: Map<String, RuntimeCatalog.Endpoint>): Map<String, List<String>> {
        val enabled = publication.endpointIds().mapNotNull(endpoints::get).filter { it.enabled() }
        val inherited = enabled.flatMap { row -> row.approvedProtocols().map { api -> api to row.id() } }.groupBy({ it.first }, { it.second })
        val selected = publication.apiEndpoints().orEmpty()
        if (selected.isEmpty()) return inherited
        return selected.mapValues { (api, order) ->
            val allowed = inherited[api].orEmpty().toSet()
            order.filter(allowed::contains)
        }.filterValues { it.isNotEmpty() }
    }
}

private fun blockedFeatures(api: String, row: RuntimeCatalog.Endpoint, compat: RuntimeCatalog.Compat?): Set<String> {
    val outbound = row.protocolConversions()[api] ?: api
    val blocked = row.unsupportedCapabilities()[outbound].orEmpty().toMutableSet()
    if (outbound == "openai-chat") for (field in compat?.stripFields().orEmpty()) when (field) {
        "tools" -> blocked.add("tools")
        "response_format" -> blocked.add("structuredOutput")
        "reasoning_effort" -> blocked.add("thinking")
    }
    if (outbound != api) blocked.addAll(listOf("vision", "structuredOutput", "thinking"))
    return blocked
}

internal data class SelectedSystemPrompt(val versions: String, val bytes: Int)

class PublicModel internal constructor(val name: String, private val byApi: Map<String, List<String>>, private val failover: RuntimeCatalog.ChatFailover,
                  private val nativeByApi: Map<String, List<String>> = byApi,
                  private val unsupported: Map<String, Map<String, Set<String>>> = emptyMap(),
                  private val promptRules: Map<Pair<String, String>, SelectedSystemPrompt> = emptyMap(),
                  internal val defaultOutput: Long? = null) {
    val apis: Set<String> get() = byApi.keys
    val headerValue: String = UriUtils.encode(name, Charsets.UTF_8)

    fun candidates(api: String, allowProtocolConversion: Boolean = false): List<String> =
        (if (allowProtocolConversion) byApi else nativeByApi)[api].orEmpty()
    fun failoverStatuses(endpoint: String): Set<Int> = failover.endpointStatuses()[endpoint] ?: failover.defaultStatuses()
    internal fun endpoints(api: ChatApi): List<String> = candidates(api.profile)
    internal fun supports(endpoint: String, api: String, required: Set<String>) =
        required.isEmpty() || unsupported[api]?.get(endpoint).orEmpty().none(required::contains)

    internal fun systemPrompts(client: AccessSnapshot.Client, endpoints: List<String>): Map<String, SelectedSystemPrompt> {
        if (promptRules.isEmpty()) return emptyMap()
        val shared = listOfNotNull(promptRules["global" to ""], promptRules["team" to client.teamId().toString()],
            promptRules["user" to client.userId().toString()], promptRules["public_model" to name])
        return buildMap {
            for (endpoint in endpoints) {
                val specific = promptRules["endpoint" to endpoint]
                val rules = if (specific == null) shared else shared + specific
                if (rules.isNotEmpty()) put(endpoint, SelectedSystemPrompt(rules.joinToString(",") { it.versions }, rules.sumOf { it.bytes }))
            }
        }
    }
}
