package org.zooway.protocol.registry

import org.zooway.common.catalog.AzureBinding
import org.zooway.common.catalog.CatalogConsumer
import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.EndpointValidationResults
import org.zooway.common.catalog.InferenceApi
import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.common.catalog.rewrite.RewritePlan
import org.zooway.common.delegation.ProviderDiscoveryTarget
import org.zooway.common.delegation.REALTIME_API
import org.zooway.common.media.MediaApi
import org.zooway.protocol.batch.BatchEndpoint
import org.zooway.protocol.batch.BatchEndpointLookup
import org.zooway.protocol.batch.BatchProviderAdapter
import org.zooway.protocol.catalog.ChatCredentials
import org.zooway.protocol.catalog.EndpointSettings
import org.zooway.protocol.catalog.ManagedCatalogKeys
import org.zooway.protocol.catalog.NativeEndpointLookup
import org.zooway.protocol.catalog.ProviderProperties
import org.zooway.protocol.catalog.ProviderProtocol
import org.zooway.protocol.catalog.ProviderSettings
import org.zooway.protocol.catalog.StaticKeyAuth
import org.zooway.protocol.catalog.UpstreamAuth
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.catalog.factory.ProviderConversation
import org.zooway.protocol.catalog.factory.ProviderTransportFactory
import org.zooway.protocol.diagnostics.DiagnosticEndpointLookup
import org.zooway.protocol.llm.BoundRewrite
import org.zooway.protocol.llm.ChatRoute
import org.zooway.protocol.llm.ChatRouteLookup
import org.zooway.protocol.llm.conversion.ConversationConversion
import org.zooway.protocol.llm.conversion.conversionApis
import org.zooway.protocol.llm.dialect.GeminiWire
import org.zooway.protocol.llm.transport.ChatClient
import org.zooway.protocol.llm.transport.StandardChatWire
import org.zooway.protocol.llm.usage.ChatUsageFormat
import org.zooway.protocol.llm.validation.PrepaidChatPolicy
import org.zooway.protocol.llm.validation.RequestFormatProvider
import org.zooway.protocol.llm.validation.RequestProfiles
import org.zooway.protocol.llm.validation.policyFor
import org.zooway.protocol.transport.OutboundHeaders
import org.zooway.protocol.transport.ProviderHttpClients
import org.zooway.protocol.transport.UpstreamProxy
import org.zooway.protocol.transport.toProxy
import org.zooway.protocol.transport.upstreamEnvironment
import java.net.URI
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.ObjectMapper

@Component
internal class EndpointRegistry(
    private val properties: ProviderProperties,
    clients: List<ChatClient>,
    formats: List<ChatUsageFormat>,
    private val mapper: ObjectMapper,
    private val credentials: ChatCredentials,
    private val httpClients: ProviderHttpClients,
    private val transportFactories: List<ProviderTransportFactory>,
    batchProviders: List<BatchProviderAdapter>,
    private val prepaidPolicies: List<PrepaidChatPolicy>,
    formatProviders: List<RequestFormatProvider>,
) : CatalogConsumer, EndpointValidationResults, NativeEndpointLookup, ChatRouteLookup, BatchEndpointLookup, DiagnosticEndpointLookup {
    private val staticProxies = buildSet {
        add(UpstreamProxy()) // Providers configured entirely through Control use the direct connector.
        for (provider in properties.providers) {
            add(provider.proxy)
            provider.endpoints.mapNotNullTo(this) { it.proxy }
        }
        transportFactories.mapNotNullTo(this) { it.staticProxy }
    }

    init { httpClients.prepare(staticProxies).invoke() }

    private val clientsById = clients.indexById("protocol", ChatClient::protocol)
    private val formatsById = formats.indexById("usage format", ChatUsageFormat::id)
    private val configured = properties.providers.indexById("provider", ProviderSettings::id)
    private val transportsById = transportFactories.filter { it.catalogMode == null }
        .indexById("provider transport", ProviderTransportFactory::providerId)
    private val conversations = transportFactories.mapNotNull { it.conversation }.indexById("conversation", ProviderConversation::protocol)
    private val batchByFormat = batchProviders.indexById("Batch usage format", BatchProviderAdapter::usageFormat)
    private val schemas = RequestProfiles(properties.validationProfiles, emptyMap(), mapper, formatProviders)
    private val chatIds = ChatApi.entries.map { it.profile }.toSet()
    private val taskApis = MediaApi.entries.filter { it.async }.map { it.id }.toSet() + "openai-batch"
    private val nativeApis = MediaApi.entries.map { it.id }.toSet() + REALTIME_API + InferenceApi.IDS
    final override var endpointChecks: List<RuntimeCatalog.EndpointCheck> = emptyList()
        private set

    override val managedCredentialIssue: String? get() = installed?.credentialIssue

    private data class Routes(val active: Set<String>, val tasks: Set<String>, val chat: Map<ChatApi, ChatRoute>,
                              val batch: BatchEndpoint?, val native: Map<String, UpstreamEndpoint>, val invalid: Set<String> = emptySet())
    private data class Installed(val revision: Long, val routes: Map<String, Routes>, val prompts: Map<String, String>,
                                 val credentialIssue: String?, val discoveries: Map<String, () -> UpstreamEndpoint>,
                                 val mixed: Map<String, RuntimeCatalog.Publication>, val models: Map<String, String>,
                                 val factories: Map<String, ProviderTransportFactory>)
    @Volatile private var installed: Installed? = null
    internal val loaded: Boolean get() = installed != null
    private fun current() = installed ?: throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Model catalog unavailable")
    private fun endpoint(id: String?) = current().routes[id]

    override fun systemPrompt(versions: String?): String? {
        if (versions == null) return null
        val prompts = current().prompts
        return versions.split(',').joinToString("\n\n") { version ->
            prompts[version] ?: throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "System prompt configuration is refreshing")
        }
    }

    // Diagnostics are keyed by the catalog provider, never by an endpoint's optional request profile.
    override fun diagnosticTransport(provider: String) =
        installed?.factories?.get(provider) ?: transportsById[provider] ?: ProviderTransportFactory.Default

    override fun presetCredentials() = presetCredentialFlags(::upstreamEnvironment) { id ->
        diagnosticTransport(id).settings(id, null, configured[id])
    }

    override fun diagnostic(id: String, api: ChatApi): Pair<Long, ChatRoute>? {
        val catalog = current()
        val row = catalog.routes[id] ?: return null
        val route = row.chat[api]?.takeIf { api.profile in row.active } ?: return null
        return catalog.revision to route
    }

    override fun diagnosticMedia(id: String, api: String): Pair<Long, UpstreamEndpoint>? {
        val catalog = current()
        val row = catalog.routes[id] ?: return null
        return catalog.revision to (row.native[api]?.takeIf { api in row.active } ?: return null)
    }

    override fun cachedDiscovery(target: ProviderDiscoveryTarget): UpstreamEndpoint? {
        val cached = installed ?: return null
        if (cached.revision != target.catalogRevision) return null
        return requireNotNull(cached.discoveries[target.providerId]).invoke()
    }

    override fun discovery(target: ProviderDiscoveryTarget, catalog: RuntimeCatalog): UpstreamEndpoint {
        // A concurrently retired/reconfigured provider requires fresh authorization before contacting it.
        require(catalog.revision() == target.catalogRevision)
        val row = catalog.providers().first { it.id() == target.providerId }
        val supplier = catalog.outbound()?.providers()?.get(row.id())
        return discoveryEndpoint(row, supplier, catalog.outbound()?.security(),
            ManagedCatalogKeys(catalog).forProvider(row.id()), connection(row, supplier))
    }

    override operator fun get(id: String?, api: ChatApi): ChatRoute? {
        val row = endpoint(id) ?: return null
        if (api.profile in row.invalid) throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Endpoint configuration unavailable")
        return row.chat[api].takeIf { api.profile in row.active }
    }
    override fun mixedRoute(id: String, api: ChatApi, name: String, revision: Long, limit: Long?): ChatRoute? {
        val snapshot = current()
        if (snapshot.revision != revision) return null
        val publication = snapshot.mixed[name] ?: return null
        val mixed = publication.mixedRoutes()[api.profile] ?: return null
        if (id !in mixed.endpointIds()) return null
        if (snapshot.models[id] != publication.modelId() && (limit == null || limit !in 1L..mixed.maxOutputTokens())) return null
        val row = snapshot.routes[id] ?: return null
        return row.chat[api]?.takeIf { api.profile in row.active && api.profile !in row.invalid }
    }
    override fun batch(id: String, existing: Boolean): BatchEndpoint? = endpoint(id)?.takeIf { "openai-batch" in (if (existing) it.tasks else it.active) }?.batch
    override fun native(id: String, api: String, existing: Boolean): UpstreamEndpoint? =
        endpoint(id)?.takeIf { api in (if (existing) it.tasks else it.active) }?.native?.get(api)

    override fun prepare(catalog: RuntimeCatalog): () -> Unit {
        val published = catalog.publications().associate { row ->
            row.publicModel() to row.requestProfiles().orEmpty().filterKeys { it in chatIds }
        }
        val managed = ManagedCatalogKeys(catalog)
        val profiles = schemas.withPublicModels(published)
        val providers = catalog.providers().associateBy { it.id() }
        val transports = mutableMapOf<String, Connection>()
        val next = mutableMapOf<String, Routes>()
        val checks = mutableListOf<RuntimeCatalog.EndpointCheck>()
        for (row in catalog.endpoints()) {
            var error: String? = null
            try {
                val transport = transports.getOrPut(row.providerId()) {
                    requireNotNull(connection(providers.getValue(row.providerId()), catalog.outbound()?.providers()?.get(row.providerId()))) {
                        "Provider unavailable on this Protocol"
                    }
                }
                next[row.id()] = routesFor(row, transport, profiles, catalog, row.protocols(), row.protocolConversions(), managed.forEndpoint(row))
            } catch (invalid: RuntimeException) {
                error = invalid.message?.take(512) ?: "Invalid endpoint configuration"
                val transport = transports[row.providerId()]
                val retained = if (transport != null && (row.approvedProtocols().isNotEmpty() || row.taskProtocols().any(taskApis::contains)))
                    approvedRoutes(row, transport, profiles, catalog, managed.forEndpoint(row)) else null
                val valid = retained ?: Routes(emptySet(), emptySet(), emptyMap(), null, emptyMap())
                val invalid = if (row.enabled()) (row.protocols() + row.protocolConversions().keys) - valid.active else emptySet()
                next[row.id()] = valid.copy(invalid = invalid)
            }
            if (row.validationStatus() != "passed" && (error == null || row.validationStatus() != "failed")) {
                checks += RuntimeCatalog.EndpointCheck(row.id(), error)
            }
        }
        val outbound = catalog.outbound()
        val configured = outbound?.providers().orEmpty().values + outbound?.endpoints().orEmpty().values
        val proxies = staticProxies + configured.mapNotNull { it.proxy()?.toProxy() }.filter { it.hasCredentials() }
        val installClients = httpClients.prepare(proxies)
        // Keep the provider's own transport even when it has no published or configured endpoint.
        val discoveries = providers.mapValues { (id, provider) ->
            val supplier = outbound?.providers()?.get(id)
            val policy = outbound?.security()
            val key = managed.forProvider(id)
            // A discovery-only provider may be incomplete. Resolve the factory now, but isolate its failure
            // from published routes and defer credential access until the operator actually requests discovery.
            val knownConnection = transports[id] ?: try { connection(provider, supplier) } catch (_: RuntimeException) { null }
            if (knownConnection != null) transports[id] = knownConnection
            val resolve = { discoveryEndpoint(provider, supplier, policy, key, knownConnection) }
            resolve
        }
        val prompts = catalog.systemPromptPrefixes().associate { it.version().toString() to it.prefix() }
        return {
            installClients()
            installed = Installed(catalog.revision(), next, prompts, managed.issue, discoveries,
                catalog.publications().filter { it.mixedRoutes().isNotEmpty() }.associateBy { it.publicModel() },
                catalog.endpoints().associate { it.id() to it.modelId() }, transports.mapValues { it.value.factory })
            transportFactories.forEach { it.installed(catalog) }
            endpointChecks = checks
        }
    }

    private class Connection(val factory: ProviderTransportFactory, val settings: ProviderSettings, val baseUrl: URI, val keyEnv: String?,
                             val adapters: Map<String, Adapter>, val overrides: Map<String, EndpointSettings>)

    // Failed additions must leave previously approved APIs and the transport for existing jobs usable.
    private fun approvedRoutes(row: RuntimeCatalog.Endpoint, connection: Connection, profiles: RequestProfiles,
                           catalog: RuntimeCatalog, managed: ManagedCatalogKeys.Key?): Routes? = try {
        val approved = row.approvedProtocols()
        val conversions = row.protocolConversions().filter { (source, target) ->
            source in approved && (target in approved || target in conversations && target in row.protocols())
        }
        routesFor(row, connection, profiles, catalog, row.protocols().intersect(approved + conversions.values), conversions, managed)
    } catch (_: RuntimeException) {
        null // The original job cannot be looked up on this Pod either.
    }

    private fun connection(row: RuntimeCatalog.Provider, supplier: RuntimeCatalog.Transport?): Connection? {
        val origin = row.baseUrl()?.let(URI::create)
        val selection = supplier?.providerAuth()
        val matches = transportFactories.filter { it.matches(row.id()) || it.catalogMode != null && it.catalogMode == selection?.mode() }
        require(matches.size <= 1) { "Multiple transport factories for provider ${row.id()}" }
        val factory = matches.firstOrNull() ?: ProviderTransportFactory.Default
        val settings = if (factory.catalogMode != null) {
            require(row.id() !in configured) { "A locally configured provider cannot change its transport" }
            factory.catalogSettings(row.id(), requireNotNull(origin), requireNotNull(selection))
        } else factory.settings(row.id(), origin, configured[row.id()]) ?: return null
        val base = origin ?: settings.baseUrl
        val adapters = settings.protocols.indexById("provider protocol", ProviderProtocol::id).mapValues { (_, protocol) ->
            val client = clientsById.getValue(conversations[protocol.id]?.client?.profile ?: protocol.id)
            require(protocol.requestStreamUsage != true || client.api == ChatApi.CHAT_COMPLETIONS) { "Stream usage applies to Chat Completions" }
            val address = when {
                protocol.baseUrl == null -> base
                origin == null -> protocol.baseUrl
                else -> origin.resolve(protocol.baseUrl.rawPath)
            }
            Adapter(client, formatsById.getValue(protocol.usageFormat ?: protocol.id), address,
                protocol.requestProfile?.also(schemas::requireKnown),
                protocol.auth ?: when (client.api) {
                    ChatApi.MESSAGES -> UpstreamAuth.X_API_KEY
                    ChatApi.GEMINI -> UpstreamAuth.GOOGLE_KEY
                    else -> UpstreamAuth.BEARER
                },
                protocol.requestStreamUsage, protocol.requestPath)
        }
        return Connection(factory, settings, base, row.apiKeyEnv() ?: settings.apiKeyEnv, adapters,
            settings.endpoints.indexById("endpoint transport", EndpointSettings::id))
    }

    private fun discoveryEndpoint(row: RuntimeCatalog.Provider, supplier: RuntimeCatalog.Transport?,
                                  policy: RuntimeCatalog.Isolation?, managed: ManagedCatalogKeys.Key?, prepared: Connection?): UpstreamEndpoint {
        val connection = requireNotNull(prepared)
        require(!connection.factory.manualModelDiscovery && supplier?.providerAuth()?.mode() != AzureBinding.MODE) {
            "This provider requires manual deployment selection"
        }
        val chat = requireNotNull(connection.adapters[ChatApi.CHAT_COMPLETIONS.profile])
        require(credentials.provider(chat.auth) === StaticKeyAuth)
        val settings = connection.settings
        val proxy = supplier?.proxy()?.toProxy() ?: settings.proxy
        require(proxy.hasCredentials())
        val headers = providerHeaders(row.id(), settings, supplier, policy).blocking(blockedHeaders(policy))
        val auth = providerAuth(connection, supplier, chat.auth, headers, connection.keyEnv, managed)
        val key = managed?.token()
        val env = if (key == null && auth != UpstreamAuth.NONE)
            credentials.validate(auth, connection.keyEnv, chat.baseUrl, settings.baseUrl, proxy) else ""
        return UpstreamEndpoint(row.id(), row.id(), "", null, chat.baseUrl, env, headers, proxy, auth, null,
            managedKey = key, authHeader = supplier?.providerAuth()?.header())
    }

    // Resolve against this instance's actual adapter and merged headers, including local settings.
    private fun providerAuth(connection: Connection, supplier: RuntimeCatalog.Transport?, method: UpstreamAuth,
                             headers: OutboundHeaders, reference: String?, managed: ManagedCatalogKeys.Key?): UpstreamAuth {
        val choice = supplier?.providerAuth()
        val id = connection.settings.id
        if (choice?.mode() == AzureBinding.MODE) {
            require(choice.validFor(id) && connection.factory.catalogMode == AzureBinding.MODE &&
                headers.availableForCredential("api-key")) { "Invalid Azure transport or conflicting api-key header" }
            if (choice.azure().identity().isEmpty()) require(method == UpstreamAuth.AZURE_KEY)
            else require(method == UpstreamAuth.AZURE_ENTRA && reference.isNullOrEmpty() && managed == null) {
                "Remove API keys before using an Azure identity"
            }
            return method
        }
        require(method != UpstreamAuth.AZURE_KEY && method != UpstreamAuth.AZURE_ENTRA) { "Azure transport required" }
        if (choice == null) return method
        require(choice.validFor(id) && method == UpstreamAuth.BEARER &&
            connection.factory === ProviderTransportFactory.Default && id !in configured) {
            "Authentication override requires a custom OpenAI-compatible provider"
        }
        if (choice.mode() == "none") {
            require(reference.isNullOrEmpty() && managed == null) { "Unauthenticated providers cannot have credentials" }
            return UpstreamAuth.NONE
        }
        require(choice.mode() == "header" && headers.availableForCredential(choice.header())) {
            "Invalid or conflicting provider authentication header"
        }
        return method
    }

    private fun providerHeaders(id: String, settings: ProviderSettings, supplier: RuntimeCatalog.Transport?,
                                policy: RuntimeCatalog.Isolation?): OutboundHeaders {
        val defaults = policy?.defaultUserAgent()?.takeIf(String::isNotBlank)?.let { mapOf("User-Agent" to it) }.orEmpty()
        val headers = OutboundHeaders.defaults(id, defaults).overlay(settings.headers)
        return if (supplier == null) headers else headers.overlay(dynamicHeaders(id, supplier))
    }

    private fun blockedHeaders(policy: RuntimeCatalog.Isolation?): Set<String> {
        val denied = policy?.extraBlockedUpstreamHeaders().orEmpty().toMutableSet()
        if (policy?.passthroughAnthropicBeta() == false) denied.add("anthropic-beta")
        return denied
    }

    private fun routesFor(row: RuntimeCatalog.Endpoint, connection: Connection, profiles: RequestProfiles,
                          catalog: RuntimeCatalog, declared: Set<String>, conversions: Map<String, String>, managed: ManagedCatalogKeys.Key?): Routes {
        val outbound = catalog.outbound()
        val transport = connection.settings
        val local = connection.overrides[row.id()]
        val model = row.upstreamModel() ?: row.modelId()
        val supplier = outbound?.providers()?.get(row.providerId())
        val azure = supplier?.providerAuth()?.azure()
        if (azure != null) {
            require(AzureBinding.validName(row.upstreamModel()) && row.providerEndpointId().isNullOrEmpty() &&
                declared.all(azure::supports) && row.taskProtocols().none(taskApis::contains)) {
                "Invalid Azure deployment or unsupported protocol"
            }
        }
        val override = outbound?.endpoints()?.get(row.id())
        val policy = outbound?.security()
        var headers = providerHeaders(row.id(), transport, supplier, policy)
        if (local != null) headers = headers.overlay(local.headers)
        if (override != null) headers = headers.overlay(dynamicHeaders(row.id(), override))
        val blocked = blockedHeaders(policy)
        headers = headers.blocking(blocked)
        val proxy = override?.proxy()?.toProxy() ?: local?.proxy ?: supplier?.proxy()?.toProxy() ?: transport.proxy
        require(proxy.hasCredentials()) { "Proxy credential unavailable on this Protocol" }
        fun target(url: URI, method: UpstreamAuth, usage: Boolean?, path: String? = null, api: ChatApi? = null): UpstreamEndpoint {
            val reference = row.apiKeyEnv() ?: connection.keyEnv
            val auth = providerAuth(connection, supplier, method, headers, reference, managed)
            val signer = credentials.provider(auth)
            val base = signer.baseUrl(url, api)
            val token = if (signer === StaticKeyAuth) managed?.token() else null
            val keyEnv = if (token == null && auth != UpstreamAuth.NONE)
                credentials.validate(auth, azure?.identity()?.takeIf { it.isNotEmpty() } ?: reference, base, transport.baseUrl, proxy) else ""
            return UpstreamEndpoint(row.id(), row.providerId(), model, row.providerEndpointId(), base, keyEnv, headers, proxy, auth,
                usage, policy?.hideProviderInErrors() == true, outbound?.transforms()?.get(row.id()), path,
                override?.forbiddenRules() ?: supplier?.forbiddenRules().orEmpty(), token, signer, supplier?.providerAuth()?.header(), azure)
        }

        val active = if (row.enabled()) (declared + conversions.keys).intersect(row.approvedProtocols()) else emptySet()
        val tasks = row.taskProtocols().intersect(taskApis)
        val supported = declared + tasks
        require(supplier?.providerAuth() == null || supported.all { it.startsWith("openai-") }) {
            "Authentication override applies only to OpenAI-compatible protocols"
        }
        require(supported.all { it in chatIds || it in nativeApis || it in conversations || it == "openai-batch" }) { "Unsupported endpoint protocol" }
        val native = supported.intersect(nativeApis).associateWith {
            if (it in InferenceApi.IDS) connection.factory.validateInference(it)
            target(connection.baseUrl, UpstreamAuth.BEARER, false)
        }
        val chat = mutableMapOf<ChatApi, ChatRoute>()
        var batch: BatchEndpoint? = null
        val privateRoutes = mutableMapOf<String, ChatRoute>()
        for (protocol in supported) {
            val isBatch = protocol == "openai-batch"
            if (protocol in nativeApis) {
                require(protocol !in declared || protocol !in row.requestProfiles().orEmpty()) { "Custom request profiles do not apply to $protocol" }
                continue
            }
            val adapter = requireNotNull(connection.adapters[if (isBatch) ChatApi.CHAT_COMPLETIONS.profile else protocol]) { "Missing adapter for $protocol" }
            val streamUsage = if (adapter.client.api == ChatApi.CHAT_COMPLETIONS) row.requestStreamUsage() ?: adapter.requestStreamUsage else false
            val auth = local?.auth ?: adapter.auth
            val selected = target(adapter.baseUrl, auth, streamUsage, adapter.requestPath, adapter.client.api)
            val conversation = conversations[protocol]
            if (conversation != null) {
                conversation.validate(auth, row.requestProfiles().orEmpty()[protocol] != null || adapter.requestProfile != null || adapter.requestPath != null)
                privateRoutes[protocol] = ChatRoute(selected, adapter.client, formatsById.getValue(protocol), profiles, null,
                    conversation.wire, prepaidPolicies.policyFor(selected, null))
                continue
            }
            val profile = if (protocol in declared) row.requestProfiles().orEmpty()[protocol]?.also(profiles::requireKnown) ?: adapter.requestProfile else null
            val overrideFormat = override?.usageFormat() ?: supplier?.usageFormat()
            val formatId = when (overrideFormat) {
                "openai" -> adapter.client.protocol.takeIf { it.startsWith("openai-") }
                "anthropic" -> ChatApi.MESSAGES.profile
                "gemini" -> ChatApi.GEMINI.profile
                else -> overrideFormat
            }
            val format = formatsById[formatId]?.takeIf { it.overrideApi == adapter.client.api } ?: adapter.format
            val wire = transportFactories.firstNotNullOfOrNull { it.wire(row.providerId(), adapter.client.api, auth) }
                ?: if (adapter.client.api == ChatApi.GEMINI) GeminiWire else StandardChatWire
            val rewrite = if (isBatch || supplier?.rewrite() == null && override?.rewrite() == null) null
                else RewritePlan.compile(adapter.client.api, supplier, override, blocked, headers.configuredNames())?.let {
                    BoundRewrite(it, catalog.revision(), row.maxOutputTokens())
                }
            val route = ChatRoute(selected, adapter.client, format, profiles, profile, wire, prepaidPolicies.policyFor(selected, profile),
                rewrite = rewrite)
            if (isBatch) {
                val provider = requireNotNull(batchByFormat[route.format.id]) { "No Batch adapter for this provider" }
                batch = BatchEndpoint(route, row.maxOutputTokens(), provider.forProvider(row.providerId()))
            } else chat[adapter.client.api] = route
        }
        for ((source, target) in conversions) {
            val inbound = conversionApis.firstOrNull { it.profile == source }
            val wire = conversionApis.firstOrNull { it.profile == target }
            val nativeRoute = privateRoutes[target] ?: chat[wire]
            require(inbound != null && nativeRoute != null && source !in declared && target in declared) { "Invalid conversation conversion $source to $target" }
            val providerFormat = conversations[target]?.format
            chat[inbound] = nativeRoute.withConversion(ConversationConversion(inbound, target, mapper, row.maxOutputTokens(), providerFormat))
        }
        return Routes(active, tasks, chat, batch, native)
    }

    private fun dynamicHeaders(id: String, value: RuntimeCatalog.Transport): OutboundHeaders {
        val fixed = value.upstreamHeaders().orEmpty().mapValues { (_, input) ->
            if (!input.startsWith("\${") || !input.endsWith('}')) input else {
                val name = input.drop(2).dropLast(1)
                require(name in properties.allowedHeaderEnv) { "Header environment variable is not enabled on this Protocol" }
                requireNotNull(upstreamEnvironment(name)) { "Missing configured header environment variable" }
            }
        }
        return OutboundHeaders.compile(id, fixed, value.upstreamHeaderGenerators().orEmpty())
    }

    private class Adapter(val client: ChatClient, val format: ChatUsageFormat, val baseUrl: URI, val requestProfile: String?,
                          val auth: UpstreamAuth, val requestStreamUsage: Boolean?, val requestPath: String?)
}

private fun <T : Any> List<T>.indexById(kind: String, idOf: (T) -> String): Map<String, T> = buildMap {
    for (item in this@indexById) {
        val id = idOf(item)
        require(id.isNotBlank()) { "Blank $kind ID" }
        require(put(id, item) == null) { "Duplicate $kind ID '$id'" }
    }
}
