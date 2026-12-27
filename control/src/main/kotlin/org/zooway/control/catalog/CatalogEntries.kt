package org.zooway.control.catalog

import com.fasterxml.jackson.annotation.JsonProperty
import org.zooway.common.credentials.CredentialKeyring
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import org.zooway.control.http.label
import org.zooway.control.http.validationMessage
import java.net.URI
import java.time.LocalDate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

internal val catalogJson: JsonMapper = JsonMapper.builder().build()

internal data class CatalogParty(val name: String? = null, val description: String? = null, val baseUrl: String? = null,
                                val apiKeyEnv: String? = null, val logoUrl: String? = null, val restore: Boolean? = null,
                                @get:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val managedApiKey: String? = null,
                                val clearManagedApiKey: Boolean? = null,
                                val providerAuth: org.zooway.common.catalog.RuntimeCatalog.ProviderAuth? = null) {
    override fun toString() = "CatalogParty"
}

internal data class CatalogModel(
    val vendorId: String? = null, val displayName: String? = null, val category: String? = null, val modelCode: String? = null,
    val description: String? = null, val version: String? = null, val contextWindow: Long? = null,
    val maxOutputTokens: Long? = null, val inputModalities: Set<String>? = null,
    val outputModalities: Set<String>? = null, val capabilities: Set<String>? = null,
    val releaseDate: LocalDate? = null, val lifecycle: String? = null, val tags: Set<String>? = null,
    val documentationUrl: String? = null, val license: String? = null, val releaseMonth: String? = null,
    val clearReleaseDate: Boolean? = null, val restore: Boolean? = null,
    val purchaseReference: JsonNode? = null,
)

internal data class CatalogEndpoint(
    val providerId: String? = null, val modelId: String? = null, val protocols: Set<String>? = null, val enabled: Boolean? = null,
    val upstreamModel: String? = null, val providerEndpointId: String? = null, val profile: String? = null,
    val requestProfiles: Map<String, String>? = null, val requestStreamUsage: Boolean? = null, val apiKeyEnv: String? = null,
    val protocolConversions: Map<String, String>? = null, val capabilitySupport: Map<String, Map<String, Boolean>>? = null,
    val inheritStreamUsage: Boolean? = null,
    val batchTimeoutReleaseConcurrency: Boolean? = null,
    @get:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val managedApiKey: String? = null,
    val clearManagedApiKey: Boolean? = null,
) {
    override fun toString() = "CatalogEndpoint"
}

internal data class PublishedEndpoint(val endpointId: String, val publicQuote: Boolean? = null, val modelId: String? = null)

internal data class CatalogPublication(
    val modelId: String? = null, val endpoints: List<PublishedEndpoint>? = null, val active: Boolean? = null,
    val guestVisible: Boolean? = null, val guestPriceMode: String? = null,
    val groupIds: Set<String>? = null, val contractTags: Set<String>? = null, val requestProfiles: Map<String, String>? = null,
    val apiEndpoints: Map<String, List<String>>? = null,
    val openToAllTeams: Boolean? = null,
    val allowMixedModels: Boolean? = null,
    val badges: List<String>? = null, val inheritBadges: Boolean? = null,
    val lifecycle: String? = null, val inheritLifecycle: Boolean? = null,
)

internal fun catalogId(value: String) = label(value.removePrefix("/"), 256)

private val referenceFields = setOf("currency", "cacheMiss", "cacheHit", "output")

// Exact strings only. An empty rate clears that field, while null is an omitted patch.
internal fun purchaseReferencePatch(input: JsonNode): Map<String, String> = buildMap {
    fun invalid(): Nothing = badInput(validationMessage("400.catalog.purchaseReference"))
    if (!input.isObject) invalid()
    for ((key, node) in input.properties()) {
        if (key !in referenceFields) invalid()
        if (node.isNull) continue
        val value = node.takeIf { it.isString }?.stringValue() ?: invalid()
        if (key == "currency") {
            if (value != "CNY" && value != "USD") invalid()
        } else if (value.isNotEmpty()) {
            val whole = value.substringBefore('.')
            val fraction = value.substringAfter('.', "")
            if (whole.length !in 1..24 || fraction.length > 18 || value.endsWith('.') ||
                whole.any { it !in '0'..'9' } || fraction.any { it !in '0'..'9' }) invalid()
        }
        put(key, value)
    }
}

// Pricing and catalog readers expose only these strings, never the extensible JSON object.
internal fun purchaseReference(encoded: String?): Map<String, String>? {
    val value = encoded?.let(catalogJson::readTree) ?: return null
    return referenceFields.mapNotNull { field ->
        value[field]?.takeIf { it.isString }?.stringValue()?.let { field to it }
    }.toMap()
}

internal fun catalogIdTaken(): Nothing = conflict(validationMessage("409.catalog.idTaken"))

internal fun String.optionalText(validate: (String) -> String): String = if (isEmpty()) "" else validate(this)

internal fun description(text: String): String = text.trim().also {
    if (it.length > 16000 || '\u0000' in it) badInput("Invalid model description")
}

internal fun documentationUrl(input: String): String = label(input, 2048).also { value ->
    val uri = runCatching { URI(value) }.getOrNull() ?: badInput("Invalid documentation URL")
    if (uri.scheme?.lowercase() !in setOf("https", "http") || uri.host.isNullOrBlank() || uri.userInfo != null)
        badInput("Documentation link must be an HTTP(S) URL")
}

internal fun names(values: Set<String>, lowercase: Boolean = false, maxLength: Int = 128) = values.map {
    label(it, maxLength).let { name -> if (lowercase) name.lowercase() else name }
}.distinct().sorted().toTypedArray()

internal fun credentialName(value: String): String = value.also {
    if (CredentialKeyring.isReservedReference(it)) badInput("The credential master key cannot be used as an upstream credential")
    if (it.length !in 1..128 || it.first() in '0'..'9' || it.any { c -> c !in 'a'..'z' && c !in 'A'..'Z' && c !in '0'..'9' && c != '_' })
        badInput("Expected the name of a credential environment variable")
}

// Stored values distinguish the adapter default from an explicit endpoint override.
internal fun streamUsageSetting(value: Boolean?) = when (value) { true -> 1; false -> 0; null -> -1 }
internal fun streamUsageOverride(setting: Int): Boolean? = when (setting) { 1 -> true; 0 -> false; else -> null }

internal fun normalizedProfiles(profiles: Map<String, String>) = profiles.entries.associate { label(it.key, 128) to label(it.value, 128) }

internal fun profileJson(profiles: Map<String, String>): String = catalogJson.writeValueAsString(normalizedProfiles(profiles))

// A healthy endpoint stays published while Protocol compiles its new transport. A new endpoint must earn its first approval.
internal const val RECHECK_TRANSPORT = "validation_status=CASE WHEN cardinality(approved_protocols)>0 THEN 'rechecking' ELSE 'pending' END,validation_error='',probe_capabilities='{}',latest_probe='{}'"

internal fun catalogProfiles(encoded: String): Map<String, String> = catalogJson.readTree(encoded).properties().associate { it.key to storedString(it.value) }

internal fun catalogRoutes(encoded: String): Map<String, List<String>> = catalogJson.readTree(encoded).properties()
    .associate { entry -> entry.key to entry.value.values().map(::storedString) }

private fun storedString(value: JsonNode): String =
    if (value.isString) value.stringValue() else error("Expected a string in the stored catalog configuration")
