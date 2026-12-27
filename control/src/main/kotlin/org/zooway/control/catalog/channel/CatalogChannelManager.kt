package org.zooway.control.catalog.channel

import org.zooway.common.catalog.AzureBinding
import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.common.credentials.CredentialKeyring
import org.zooway.control.catalog.BEDROCK_CONVERSE
import org.zooway.control.catalog.CatalogEndpoint
import org.zooway.control.catalog.catalogId
import org.zooway.control.catalog.catalogJson
import org.zooway.control.catalog.CatalogModel
import org.zooway.control.catalog.CatalogParty
import org.zooway.control.catalog.chatCapabilities
import org.zooway.control.catalog.convertibleChatProtocols
import org.zooway.control.catalog.credentialName
import org.zooway.control.catalog.description
import org.zooway.control.catalog.documentationUrl
import org.zooway.control.catalog.EndpointConfig
import org.zooway.control.catalog.ModelCatalogRepo
import org.zooway.control.catalog.names
import org.zooway.control.catalog.normalizedProfiles
import org.zooway.control.catalog.optionalText
import org.zooway.control.catalog.purchaseReferencePatch
import org.zooway.control.catalog.streamUsageSetting
import org.zooway.control.config.SystemConfigRepo
import org.zooway.control.http.badInput
import org.zooway.control.http.label
import org.zooway.control.http.validationMessage
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.net.URI
import java.time.YearMonth

/** Called under the catalog revision lock for individual edits and batch imports. */
internal class CatalogChannelManager(
    private val repo: ModelCatalogRepo,
    private val keys: CredentialKeyring,
    private val config: SystemConfigRepo,
) {
    fun vendor(id: String, body: CatalogParty) {
        if (body.providerAuth != null) badInput(validationMessage("400.catalog.providerAuth"))
        if (body.managedApiKey != null || body.clearManagedApiKey == true) badInput("Managed credentials belong to providers or endpoints")
        val key = catalogId(id)
        val fields = buildMap {
            body.name?.let { put("name", label(it, 256)) }
            body.description?.let { put("description", description(it)) }
            body.logoUrl?.let { put("logo_url", it.optionalText(::documentationUrl)) }
        }
        repo.saveVendor(key, fields, restore = body.restore == true, required = mapOf("name" to "name"))
        repo.audit("catalog.vendor_updated", "vendor", key, summary = mapOf("fields" to fields.keys))
    }

    fun model(id: String, body: CatalogModel) {
        val key = catalogId(id)
        val reference = body.purchaseReference?.takeUnless { it.isNull }?.let(::purchaseReferencePatch).orEmpty()
        val fields = buildMap<String, Any?> {
            body.vendorId?.let { put("vendor_id", label(it, 256)) }
            body.displayName?.let { put("display_name", label(it, 256)) }
            body.category?.let { put("category", label(it, 80).lowercase()) }
            body.modelCode?.let { put("model_code", if (it.isEmpty()) key else label(it, 256)) }
            body.description?.let { put("description", description(it)) }
            body.version?.let { put("version", it.optionalText { value -> label(value, 128) }) }
            body.contextWindow?.let { put("context_window", tokenLimit(it)) }
            body.maxOutputTokens?.let { put("max_output_tokens", tokenLimit(it)) }
            body.inputModalities?.let { put("input_modalities", names(it, true)) }
            body.outputModalities?.let { put("output_modalities", names(it, true)) }
            body.capabilities?.let { put("capabilities", names(it, true)) }
            body.tags?.let { put("tags", names(it, true)) }
            if (body.clearReleaseDate == true && body.releaseDate != null) badInput("Specify releaseDate or clearReleaseDate")
            if (body.clearReleaseDate == true || body.releaseDate != null) put("release_date", body.releaseDate ?: java.time.LocalDate.EPOCH)
            body.releaseMonth?.let { put("release_month", it.optionalText { month ->
                runCatching { YearMonth.parse(month).toString() }.getOrElse { badInput("Expected YYYY-MM") }
            }) }
            body.lifecycle?.let { put("lifecycle", it.optionalText { value -> label(value, 80).lowercase() }) }
            body.documentationUrl?.let { put("documentation_url", it.optionalText(::documentationUrl)) }
            body.license?.let { put("license", it.optionalText { value -> label(value, 256) }) }
        }
        val required = mapOf("vendor_id" to "vendorId", "display_name" to "displayName", "category" to "category")
        repo.saveModel(key, fields, restore = body.restore == true,
            createDefaults = mapOf("model_code" to key), required = required)
        if (reference.isNotEmpty()) repo.mergePurchaseReference(key, reference)
        val changed = if (reference.isEmpty()) fields.keys else fields.keys + "purchaseReference"
        repo.audit("catalog.model_updated", "model", key, summary = mapOf("fields" to changed))
    }

    private fun tokenLimit(value: Long): Long = if (value == -1L || value > 0) value
        else badInput("Token limits must be positive or -1 to clear")

    fun provider(id: String, body: CatalogParty, onDeployment: (String) -> Unit = {}): ManagedKeyChange? {
        val key = catalogId(id)
        val saved = repo.providerAddress(key)
        val azure = body.providerAuth?.mode()?.let { it == AzureBinding.MODE } ?: (saved?.second != null)
        if (saved != null && azure != (saved.second != null)) badInput(validationMessage("400.catalog.azureProvider"))
        val parsed = if (azure) azureAddress(body.baseUrl ?: saved?.first) else null
        val auth = if (parsed == null) body.providerAuth else azureAuth(key, body, parsed, saved)
        val origin = parsed?.origin() ?: body.baseUrl?.optionalText { locator ->
            val uri = URI(documentationUrl(locator))
            if (uri.query != null || uri.fragment != null) badInput("Provider base URL cannot have a query or fragment")
            uri.toString()
        }
        if (auth?.validFor(key) == false) badInput(validationMessage("400.catalog.providerAuth"))
        val change = credentialChange("provider", key, body.managedApiKey, body.clearManagedApiKey, body.apiKeyEnv)
        val credential = if (body.managedApiKey != null) "" else body.apiKeyEnv?.optionalText(::credentialName)
        if (origin != null || credential != null || change != null) {
            repo.recheckProviderEndpoints(key, origin, credential, change != null, azure)
        }
        val fields = buildMap {
            body.name?.let { put("name", label(it, 256)) }
            body.description?.let { put("description", description(it)) }
            origin?.let { put("base_url", it) }
            credential?.let { put("api_key_env", it) }
            change?.let { putAll(it.columns) }
        }
        repo.saveProvider(key, fields, restore = body.restore == true, required = mapOf("name" to "name"))
        auth?.let { repo.writeProviderAuth(key, it) }
        repo.checkProviderAuth(provider = key)
        parsed?.deployment()?.let(onDeployment)
        return change
    }

    private fun azureAddress(input: String?) = try {
        AzureBinding.Address.parse(input?.trim())
    } catch (_: IllegalArgumentException) {
        badInput(validationMessage("400.catalog.azureAddress"))
    }

    private fun azureAuth(key: String, body: CatalogParty, address: AzureBinding.Address,
                          saved: Pair<String, AzureBinding?>?): RuntimeCatalog.ProviderAuth {
        val requested = body.providerAuth?.azure()
        val previous = saved?.second
        val version = requested?.version() ?: address.version() ?: previous?.version() ?: AzureBinding.V1
        val alias = requested?.identity() ?: previous?.identity().orEmpty()
        val binding = AzureBinding(version, alias)
        if (!binding.valid() || !body.providerAuth?.header().isNullOrEmpty() ||
            address.version() != null && address.version() != version) badInput(validationMessage("400.catalog.azureAddress"))
        if (saved != null && address.origin() != saved.first) {
            val rebound = !requested?.identity().isNullOrEmpty() || !body.managedApiKey.isNullOrEmpty() || !body.apiKeyEnv.isNullOrEmpty()
            if (!rebound || repo.hasEndpointCredential(key)) badInput(validationMessage("400.catalog.azureRebind"))
        }
        return RuntimeCatalog.ProviderAuth(AzureBinding.MODE, null, binding)
    }

    fun endpoint(id: String, body: CatalogEndpoint, onCredential: (ManagedKeyChange) -> Unit): Boolean {
        val key = catalogId(id)
        if (!saveEndpoint(key, body, onCredential)) return false
        body.batchTimeoutReleaseConcurrency?.let { release ->
            repo.batchTimeoutRelease(key, release)
        }
        return true
    }

    private fun saveEndpoint(key: String, body: CatalogEndpoint, onCredential: (ManagedKeyChange) -> Unit): Boolean {
        val previous = repo.savedEndpoint(key)
        val old = previous?.config
        val config = resolve(body, old)
        val azure = repo.providerAddress(config.providerId)?.second
        if (azure != null && (!AzureBinding.validName(config.upstreamModel) || config.providerEndpointId != null ||
                !config.protocols.all(azure::supports))) badInput(validationMessage("400.catalog.azureDeployment"))
        if (config.protocols.isEmpty()) badInput("Specify at least one protocol")
        if (!config.protocols.containsAll(config.requestProfiles.keys)) badInput("An endpoint profile must belong to an enabled protocol")
        if (config.capabilitySupport.any { (api, flags) -> api !in config.protocols || flags.keys.any { it !in chatCapabilities } })
            badInput("Unknown native protocol or routing capability")
        for ((source, target) in config.protocolConversions) {
            if (source !in convertibleChatProtocols || (target !in convertibleChatProtocols && target != BEDROCK_CONVERSE) ||
                source in config.protocols || target !in config.protocols)
                badInput("Each conversion must map a non-native chat protocol to a declared native chat protocol")
        }
        if (old != null && (old.providerId != config.providerId || old.modelId != config.modelId)) return false
        val change = credentialChange("endpoint", key, body.managedApiKey, body.clearManagedApiKey, body.apiKeyEnv)
        if (change == null && previous != null && !previous.deleted && old == config) return true
        if (change == null && previous != null && !previous.deleted && previous.config.copy(capabilitySupport = config.capabilitySupport) == config) {
            repo.updateCapabilities(key, config.capabilitySupport)
            return true
        }
        if (old?.enabled == true && !previous.deleted && (!config.protocols.containsAll(old.protocols) || !config.supported().containsAll(old.supported()))) {
            throw ResponseStatusException(HttpStatus.CONFLICT, "Disable the endpoint before removing supported protocols")
        }
        val recheck = azure == null && previous != null && !previous.deleted && previous.config.enabled && config.enabled &&
            previous.approved == config.supported() && previous.config.protocols == config.protocols && previous.config.protocolConversions == config.protocolConversions &&
            previous.config.requestProfiles == config.requestProfiles
        val approved = when {
            azure != null -> emptySet()
            recheck -> previous.approved
            else -> previous?.stillApproved(config).orEmpty()
        }
        // Previously accepted jobs keep their adapter even when an edit requires fresh approval for new calls.
        val retired = previous?.retiredProtocols.orEmpty() + previous?.approved.orEmpty().intersect(old?.protocols.orEmpty())
        repo.saveEndpoint(key, mapOf("provider_id" to config.providerId, "model_id" to config.modelId,
            "upstream_model" to config.upstreamModel.orEmpty(), "provider_endpoint_id" to config.providerEndpointId.orEmpty(),
            "protocols" to config.protocols.toTypedArray(), "retired_protocols" to retired.sorted().toTypedArray(), "enabled" to config.enabled,
            "protocol_conversions" to catalogJson.writeValueAsString(config.protocolConversions),
            "approved_protocols" to approved.sorted().toTypedArray(), "validation_status" to if (recheck) "rechecking" else "pending",
            "validation_error" to "", "profile" to config.profile.orEmpty(), "request_profiles" to catalogJson.writeValueAsString(config.requestProfiles),
            "request_stream_usage" to streamUsageSetting(config.requestStreamUsage), "api_key_env" to config.apiKeyEnv.orEmpty()) + change?.columns.orEmpty())
        repo.resetProbedCapabilities(key, config.capabilitySupport)
        repo.checkProviderAuth(provider = config.providerId)
        change?.let(onCredential)
        return true
    }

    private fun resolve(edit: CatalogEndpoint, old: EndpointConfig?): EndpointConfig {
        if (edit.inheritStreamUsage == true && edit.requestStreamUsage != null) badInput("Specify requestStreamUsage or inheritStreamUsage")
        fun optional(value: String?, previous: String?, max: Int): String? =
            (value ?: previous)?.takeIf { it.isNotEmpty() }?.let { label(it, max) }
        return EndpointConfig(
            providerId = label(edit.providerId ?: old?.providerId ?: badInput("Missing providerId"), 256),
            modelId = label(edit.modelId ?: old?.modelId ?: badInput("Missing modelId"), 256),
            protocols = edit.protocols?.let { names(it, true).toSet() } ?: old?.protocols.orEmpty(),
            enabled = edit.enabled ?: old?.enabled ?: true,
            upstreamModel = optional(edit.upstreamModel, old?.upstreamModel, 256),
            providerEndpointId = optional(edit.providerEndpointId, old?.providerEndpointId, 256),
            profile = optional(edit.profile, old?.profile, 128),
            requestProfiles = edit.requestProfiles?.let(::normalizedProfiles) ?: old?.requestProfiles.orEmpty(),
            requestStreamUsage = if (edit.inheritStreamUsage == true) null else edit.requestStreamUsage ?: old?.requestStreamUsage,
            apiKeyEnv = if (edit.managedApiKey == null) (edit.apiKeyEnv ?: old?.apiKeyEnv)?.takeIf(String::isNotEmpty)?.let(::credentialName) else null,
            protocolConversions = edit.protocolConversions ?: old?.protocolConversions.orEmpty(),
            capabilitySupport = edit.capabilitySupport ?: old?.capabilitySupport.orEmpty(),
        )
    }

    private fun credentialChange(kind: String, id: String, input: String?, clear: Boolean?, env: String?): ManagedKeyChange? {
        if (input != null && (clear == true || !env.isNullOrEmpty()) || clear == true && !env.isNullOrEmpty())
            badInput("Choose a managed API key, an environment reference, or an explicit clear")
        if (input == null && clear != true && env.isNullOrEmpty()) return null
        val previous = repo.currentMask(kind, id)
        if (input == null) return previous?.let { ManagedKeyChange(null, "clear", it.first, it.second) }
        if (input.length !in 1..8192 || input.any { it.code !in 33..126 })
            badInput("A managed API key must contain 1 to 8192 visible ASCII characters without spaces")
        val sealed = try {
            keys.seal(kind, id, input).also {
                val version = it.version()
                keys.verify(version, config.registerKey(version, keys.keyCheck(version)))
            }
        } catch (invalid: IllegalArgumentException) {
            throw ResponseStatusException(HttpStatus.CONFLICT, invalid.message ?: "Check ZOOWAY_CREDENTIAL_KEY or run init-env")
        }
        return ManagedKeyChange(sealed, if (previous == null) "set" else "rotate", CredentialKeyring.mask(input),
            CredentialKeyring.fingerprint(input))
    }
}
