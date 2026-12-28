package org.zooway.gateway.routing

import org.zooway.common.catalog.CatalogConsumer
import org.zooway.common.access.AccessSnapshot
import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.common.catalog.rewrite.RewritePlan
import org.zooway.common.delegation.TrialTarget
import org.zooway.gateway.config.GatewaySettings
import org.zooway.gateway.http.GatewayAdmissionFailure
import org.springframework.stereotype.Component
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.util.UriUtils

@Component
class GatewayModels(
    private val routing: GatewaySettings,
) : CatalogConsumer {
    private data class Endpoint(val provider: String, val model: String, val tasks: Set<String>, val native: Set<String>)
    private data class Routes(val models: Map<String, PublicModel>, val endpoints: Map<String, Endpoint>,
                              val revision: Long, val prompts: Map<Pair<String,String>, SelectedSystemPrompt>)
    @Volatile private var routes: Routes? = null
    internal val loaded: Boolean get() = routes != null
    internal val installedRevision: Long? get() = routes?.revision
    private fun current() = routes ?: throw GatewayAdmissionFailure("model_catalog", "not_loaded", "Model catalog unavailable")

    val byName: Map<String, PublicModel> get() = current().models
    fun endpointsFor(apis: Set<String>): Set<String> =
        current().endpoints.filterValues { endpoint -> endpoint.tasks.any { it in apis } }.keys

    internal fun trial(target: TrialTarget): PublicModel {
        val snapshot = current()
        if (snapshot.revision != target.catalogRevision) throw ResponseStatusException(HttpStatus.CONFLICT)
        val row = snapshot.endpoints[target.endpointId]
        if (row == null || row.provider != target.providerId || target.protocol !in row.native ||
            (routing.chatModel.isNotEmpty() && routing.chatModel != target.publicModel))
            throw ResponseStatusException(HttpStatus.FORBIDDEN)
        if (target.published) return snapshot.models[target.publicModel] ?: throw ResponseStatusException(HttpStatus.FORBIDDEN)
        if (row.model != target.publicModel) throw ResponseStatusException(HttpStatus.CONFLICT)
        return PublicModel(target.publicModel, mapOf(target.protocol to listOf(target.endpointId)),
            RuntimeCatalog.ChatFailover(emptySet(), emptyMap()), promptRules = snapshot.prompts, catalogRevision = snapshot.revision)
    }

    override fun prepare(catalog: RuntimeCatalog): () -> Unit {
        val promptRules = catalog.systemPromptPrefixes().associate { rule ->
            (rule.scope() to rule.target()) to SelectedSystemPrompt(rule.version().toString(), rule.prefix().toByteArray(Charsets.UTF_8).size + 2)
        }
        val endpoints = catalog.endpoints().filter { endpoint ->
            val provider = endpoint.providerId()
            routing.providerEnabled[provider] != false && (routing.bailianEnabled || !RuntimeCatalog.Provider.isBailian(provider))
        }.associateBy { it.id() }
        val rewrites = catalog.outbound()?.let { chatRewrites(it, endpoints.values) }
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
                // Single-model calls retain the original defaults. Mixed text calls use the published envelope below.
                val defaultOutput = when (publication.modelId()) {
                    "deepseek-flash" -> 8192L
                    "qwen3.8-flash" -> 16384L
                    else -> null
                }
                val primary = publication.endpointIds().filter { endpoints[it]?.modelId() == publication.modelId() }.toSet()
                put(name, PublicModel(name, byApi, catalog.chatFailover(), native, denied, promptRules, defaultOutput,
                    publication.mixedRoutes(), primary, catalog.revision(), rewrites))
            }
        }
        val local = endpoints.mapValues { (_, row) ->
            val native = if (row.enabled()) row.protocols().intersect(row.approvedProtocols()) else emptySet()
            Endpoint(row.providerId(), row.modelId(), row.taskProtocols(), native)
        }
        val next = Routes(models, local, catalog.revision(), promptRules)
        return { routes = next }
    }

    private fun publishedRoutes(publication: RuntimeCatalog.Publication, endpoints: Map<String, RuntimeCatalog.Endpoint>): Map<String, List<String>> {
        val enabled = publication.endpointIds().mapNotNull(endpoints::get).filter { it.enabled() }
        val inherited = enabled.flatMap { row -> row.approvedProtocols().map { api -> api to row.id() } }.groupBy({ it.first }, { it.second })
        val selected = publication.apiEndpoints() + publication.mixedRoutes().mapValues { it.value.endpointIds() }
        if (selected.isEmpty()) return inherited
        return selected.mapValues { (api, order) ->
            val allowed = inherited[api].orEmpty().toSet()
            order.filter { id -> id in allowed && (api !in publication.mixedRoutes() || api in endpoints.getValue(id).protocols()) }
        }.filterValues { it.isNotEmpty() }
    }
}

// This table belongs to the publication snapshot. A retry must never use a fresher set of header permissions.
private fun chatRewrites(outbound: RuntimeCatalog.Outbound, endpoints: Collection<RuntimeCatalog.Endpoint>):
        Map<String, Map<String, RewritePlan>>? {
    val plans = mutableMapOf<String, Map<String, RewritePlan>>()
    val blocked = outbound.security()?.extraBlockedUpstreamHeaders().orEmpty().toSet()
    for (row in endpoints) {
        if (!row.enabled() || row.approvedProtocols().isEmpty()) continue
        val provider = outbound.providers()?.get(row.providerId())
        val endpoint = outbound.endpoints()?.get(row.id())
        if (provider?.rewrite() == null && endpoint?.rewrite() == null) continue
        val selected = mutableMapOf<String, RewritePlan>()
        for (api in RewritePlan.protocols) {
            if (api.profile !in row.protocols()) continue
            val plan = RewritePlan.compile(api, provider, endpoint, blocked) ?: continue
            selected[api.profile] = plan
            for ((source, target) in row.protocolConversions()) if (target == api.profile) selected[source] = plan
        }
        if (selected.isNotEmpty()) plans[row.id()] = selected
    }
    return plans.takeIf { it.isNotEmpty() }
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
                  internal val defaultOutput: Long? = null,
                  internal val mixedRoutes: Map<String, RuntimeCatalog.MixedRoute> = emptyMap(),
                  internal val primaryEndpoints: Set<String> = emptySet(),
                  internal val catalogRevision: Long = 0L,
                  private val rewrites: Map<String, Map<String, RewritePlan>>? = null) {
    val apis: Set<String> get() = byApi.keys
    val headerValue: String = UriUtils.encode(name, Charsets.UTF_8)

    fun candidates(api: String, allowProtocolConversion: Boolean = false): List<String> =
        (if (allowProtocolConversion) byApi else nativeByApi)[api].orEmpty()
    fun failoverStatuses(endpoint: String): Set<Int> = failover.endpointStatuses()[endpoint] ?: failover.defaultStatuses()
    internal fun rewrite(endpoint: String, api: ChatApi): RewritePlan? = rewrites?.get(endpoint)?.get(api.profile)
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
