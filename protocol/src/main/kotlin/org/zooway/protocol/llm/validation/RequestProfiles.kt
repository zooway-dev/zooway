package org.zooway.protocol.llm.validation

import com.networknt.schema.Schema
import com.networknt.schema.SchemaLocation
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SchemaRegistryConfig
import com.networknt.schema.dialect.Dialect
import com.networknt.schema.dialect.Dialects
import com.networknt.schema.path.NodePath
import com.networknt.schema.path.PathType
import com.networknt.schema.resource.ClasspathResourceLoader
import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.common.delegation.PREPAID_MAX_OUTPUT_HEADER
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.transport.STANDARD_MESSAGES_VERSION
import java.math.BigDecimal
import org.slf4j.LoggerFactory
import org.springframework.core.io.DefaultResourceLoader
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

internal class RequestProfileRejection(val profile: String, status: HttpStatus, detail: String) : ResponseStatusException(status, detail)

internal const val PREPAID_TEXT = "prepaid-single-text-generation"
private const val PREPAID_GEMINI = "prepaid-gemini-generation"

internal fun rejectPrepaid(reason: String, api: ChatApi = ChatApi.CHAT_COMPLETIONS): Nothing {
    val profile = if (api == ChatApi.GEMINI) PREPAID_GEMINI else PREPAID_TEXT
    throw RequestProfileRejection(profile, HttpStatus.BAD_REQUEST, reason)
}

private val prepaidOutputFields = setOf("max_tokens", "max_completion_tokens", "max_output_tokens")
private val messageHints = setOf("metadata", "context_management", "output_config")
private val responseHints = setOf("client_metadata", "prompt_cache_key", "include", "reasoning")
private val messageBetas = setOf("claude-code-20250219", "context-management-2025-06-27", "interleaved-thinking-2025-05-14",
    "fine-grained-tool-streaming-2025-05-14", "prompt-caching-2024-07-31", "context-1m-2025-08-07",
    "mid-conversation-system-2026-04-07", "effort-2025-11-24")

// Schema validation checks each hint's contents. Keep these native client extensions out of conversions and Batch.
private fun checkClientOptions(request: ObjectNode, api: ChatApi, headers: HttpHeaders, foreground: Boolean,
                               nativeClientHints: Boolean, meteredSearch: Boolean) {
    fun reject(reason: String): Nothing = rejectPrepaid(reason)
    val messages = nativeClientHints && api == ChatApi.MESSAGES
    val responses = nativeClientHints && api == ChatApi.RESPONSES
    if (api == ChatApi.MESSAGES) {
        if (headers["anthropic-version"]?.let { it.singleOrNull() != STANDARD_MESSAGES_VERSION } == true)
            reject("Prepaid Messages requires anthropic-version $STANDARD_MESSAGES_VERSION")
        // Validate the original identifier. Only the bounded diagnostic may drop unprintable characters.
        val rejected = headers["anthropic-beta"].orEmpty().asSequence()
            .flatMap { it.splitToSequence(',') }.map { it.trim(' ', '\t') }
            .filterNot { messages && it in messageBetas }
            .map { name -> name.take(64).filter { it in '!'..'~' }.ifEmpty { "(empty)" } }
            .distinct().take(4).joinToString(", ")
        if (rejected.isNotEmpty()) reject("Unsupported anthropic-beta feature for prepaid Messages: $rejected")
    }
    if (!messages && messageHints.any(request::has)) reject("These prepaid Messages options require a native endpoint that supports client extensions")
    if (!responses && responseHints.any(request::has)) reject("These prepaid Responses options require a native endpoint that supports client extensions")
    var search = false
    for (tool in request.path("tools")) when (tool.path("type").asString("")) {
        "web_search" -> {
            if (!meteredSearch || api != ChatApi.RESPONSES || search)
                reject("Prepaid web_search requires a single declaration on a native Responses endpoint with metered search")
            search = true
        }
        "namespace" -> if (!responses) reject("Prepaid function namespaces require a native Responses endpoint that supports client extensions")
    }
    if (!responses && (request.path("input").any { it.has("namespace") } || request.path("messages").any { it.has("namespace") }))
        reject("Unexpected prepaid function namespace")
    // Only native content scanned by Gateway for full-window funding can carry images. Batch stays text-only.
    val input = if (api == ChatApi.RESPONSES) "input" else "messages"
    if (request.has(if (input == "input") "messages" else "input")) reject("Unexpected prepaid input field for ${api.profile}")
    for (message in request.path(input)) {
        // Some Chat clients replay assistant text as reasoning instead of reasoning_content.
        if (message.has("reasoning") && (!foreground || api != ChatApi.CHAT_COMPLETIONS ||
                message.path("role").asString("") != "assistant" || message.has("reasoning_content")))
            reject("Prepaid reasoning history requires a single assistant field in foreground Chat")
        for (part in message.path("content")) {
            val native = when (part.path("type").asString("")) {
                "image_url" -> ChatApi.CHAT_COMPLETIONS
                "input_image" -> ChatApi.RESPONSES
                "image" -> ChatApi.MESSAGES
                else -> continue
            }
            if (!foreground || api != native) reject("This image requires a foreground ${native.profile} request")
        }
    }
}

private fun loadSchemas(locations: Map<String, String>, mapper: ObjectMapper, formatProviders: List<RequestFormatProvider>): Map<String, Schema> {
    val dialect = Dialect.builder(Dialects.getDraft202012()).formats(requestFormats(formatProviders)).build()
    val registry = SchemaRegistry.withDialect(dialect) { builder ->
        builder.schemaRegistryConfig(SchemaRegistryConfig.builder().failFast(true).formatAssertionsEnabled(true).build())
        builder.resourceLoaders { loaders ->
            loaders.add(ClasspathResourceLoader.getInstance())
            loaders.add { iri -> throw IllegalArgumentException("Unresolved external request schema reference '$iri'") }
        }
    }
    val meta = registry.getSchema(SchemaLocation.of(Dialects.getDraft202012().id))
    val resources = DefaultResourceLoader()
    return locations.mapValues { (name, location) ->
        require(location.startsWith("classpath:") || location.startsWith("file:")) { "Expected a local schema for '$name'" }
        val definition = resources.getResource(location).inputStream.use { mapper.readTree(it) }
        require(meta.validate(definition).isEmpty()) { "Invalid JSON Schema in request profile '$name'" }
        registry.getSchema(definition).also { it.initializeValidators() }
    }
}

internal class RequestProfiles private constructor(
    private val schemas: Map<String, Schema>, private val publicModels: Map<String, Map<String, String>>,
) {
    constructor(locations: Map<String, String>, publicModels: Map<String, Map<String, String>>, mapper: ObjectMapper,
                formatProviders: List<RequestFormatProvider>) :
        this(loadSchemas(locations + listOf(PREPAID_TEXT, PREPAID_GEMINI).associateWith { "classpath:/validation/$it.json" },
            mapper, formatProviders), publicModels)

    private val log = LoggerFactory.getLogger(javaClass)
    private val geminiLabels = schemas.getValue(PREPAID_GEMINI)
        .getSubSchema(NodePath(PathType.JSON_POINTER).append("properties").append("labels"))

    fun withPublicModels(models: Map<String, Map<String, String>>) = RequestProfiles(schemas, models)

    init {
        val apis = ChatApi.entries.map { it.profile }
        apis.forEach(::requireKnown)
        for ((name, profiles) in publicModels) {
            require(apis.containsAll(profiles.keys)) { "Unknown API in request profiles for '$name': ${profiles.keys - apis}" }
            profiles.values.forEach(::requireKnown)
        }
    }

    fun requireKnown(profile: String) {
        require(profile in schemas) { "Unknown request profile '$profile'" }
    }

    private fun prepaidCeiling(headers: HttpHeaders): Long? {
        val grant = headers[PREPAID_MAX_OUTPUT_HEADER] ?: return null
        return grant.singleOrNull()?.toLongOrNull()?.takeIf { it > 0 }
            ?: throw ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Invalid prepaid output authorization")
    }

    fun preparePrepaid(request: ObjectNode, api: ChatApi, headers: HttpHeaders, endpoint: String, foreground: Boolean = false,
                       nativeClientHints: Boolean = false, meteredSearch: Boolean = false) {
        val ceiling = prepaidCeiling(headers) ?: return
        if (api == ChatApi.GEMINI) {
            check(request, PREPAID_GEMINI, HttpStatus.BAD_REQUEST, endpoint)
            if (request.get("generationConfig")?.propertyNames()?.any { '_' in it } == true)
                throw RequestProfileRejection(PREPAID_GEMINI, HttpStatus.BAD_REQUEST, "Use Gemini's native generationConfig field names")
            geminiOutputLimit(request, ceiling, fill = true)
            return
        }
        checkClientOptions(request, api, headers, foreground, foreground && nativeClientHints, foreground && meteredSearch)
        check(request, PREPAID_TEXT, HttpStatus.BAD_REQUEST, endpoint)
        // Batch manifests have separate funding rules. Keep their existing allowlist when estimating each row.
        if (!foreground && (request.has("thinking") || request.has("enable_thinking") || request.has("response_format") || request.has("reasoning_effort")))
            throw RequestProfileRejection(PREPAID_TEXT, HttpStatus.BAD_REQUEST, "These options require a foreground endpoint")
        if (api != ChatApi.CHAT_COMPLETIONS && (request.has("response_format") || request.has("reasoning_effort") || request.has("enable_thinking")))
            throw RequestProfileRejection(PREPAID_TEXT, HttpStatus.BAD_REQUEST, "These prepaid options require Chat Completions")
        if (request.has("thinking") && api != ChatApi.CHAT_COMPLETIONS && api != ChatApi.MESSAGES)
            throw RequestProfileRejection(PREPAID_TEXT, HttpStatus.BAD_REQUEST, "Prepaid thinking requires Chat Completions or Messages")
        textOutputLimit(request, api, ceiling, fill = true)
    }

    /** Caller input already passed the closed schema. A rule may add a supplier extension, but
     * may never remove an approved cap or introduce a second generation or an unbounded budget. */
    fun verifyRewrittenOutput(request: ObjectNode, api: ChatApi, headers: HttpHeaders) {
        val ceiling = prepaidCeiling(headers) ?: return
        if (api != ChatApi.CHAT_COMPLETIONS && request.path("enable_thinking").asBoolean(false))
            rejectPrepaid("This prepaid API does not support enable_thinking", api)
        if (api == ChatApi.GEMINI) {
            val config = request.path("generationConfig")
            if (config.exceedsSingle("candidateCount"))
                rejectPrepaid("Only one prepaid Gemini candidate is allowed", api)
            // Reuse the exact limits for known labels without closing the body to administrator extensions.
            if (request.has("labels") && geminiLabels.validate(request.get("labels")).isNotEmpty())
                throw RequestProfileRejection(PREPAID_GEMINI, HttpStatus.BAD_REQUEST, "Invalid prepaid Gemini labels")
            geminiOutputLimit(request, ceiling, fill = false)
        } else {
            if (request.exceedsSingle("n") || request.exceedsSingle("best_of"))
                rejectPrepaid("Only one prepaid generation is allowed")
            textOutputLimit(request, api, ceiling, fill = false)
        }
    }

    private fun JsonNode.exceedsSingle(name: String): Boolean {
        val count = get(name) ?: return false
        return !count.isNumber || count.decimalValue().compareTo(BigDecimal.ONE) != 0
    }

    private fun textOutputLimit(request: ObjectNode, api: ChatApi, ceiling: Long, fill: Boolean) {
        val supplied = prepaidOutputFields.filter(request::hasNonNull)
        val defaultField = api.topLevelOutputLimit
            ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported prepaid API")
        val field = supplied.singleOrNull() ?: defaultField
        val allowed = field == defaultField || (api == ChatApi.CHAT_COMPLETIONS && field == "max_completion_tokens")
        if (supplied.size > 1 || !allowed) throw RequestProfileRejection(PREPAID_TEXT, HttpStatus.BAD_REQUEST, "Unexpected prepaid output limit field")
        val requested = request.get(field)?.takeUnless { it.isNull }
        if (requested == null && fill) request.put(field, ceiling)
        else if (requested == null || !requested.isIntegralNumber || !requested.canConvertToLong() || requested.longValue() !in 1L..ceiling) {
            throw RequestProfileRejection(PREPAID_TEXT, HttpStatus.BAD_REQUEST, "The prepaid output limit must be between 1 and $ceiling tokens")
        }
        // Compatible providers disagree on alias precedence. Send exactly one positive limit.
        for (alias in prepaidOutputFields) if (alias != field) request.remove(alias)
    }

    private fun geminiOutputLimit(request: ObjectNode, ceiling: Long, fill: Boolean) {
        val config = request.get("generationConfig")
        val requested = config?.get("maxOutputTokens")
        if (requested == null && fill) request.withObjectProperty("generationConfig").put("maxOutputTokens", ceiling)
        else if (requested == null || !requested.isIntegralNumber || !requested.canConvertToLong() || requested.longValue() !in 1..ceiling)
            throw RequestProfileRejection(PREPAID_GEMINI, HttpStatus.BAD_REQUEST, "Invalid prepaid Gemini output limit")
    }

    fun validate(request: ObjectNode, api: ChatApi, publicModel: String?, endpoint: UpstreamEndpoint, supplier: String?,
                 adapt: (() -> Unit)? = null, checkPublication: Boolean = true, compat: RuntimeCatalog.Compat? = null,
                 recheckNative: Boolean = false) {
        val published = if (checkPublication) publicModels[publicModel]?.get(api.profile) else null
        // Validation is synchronous. Present each contract with its own model name, then hand the original delegation to the client.
        val originalModel = request.get("model")
        val publicName = publicModel ?: endpoint.outboundModel
        try {
            request.put("model", publicName)
            check(request, api.profile, HttpStatus.BAD_REQUEST, endpoint.id)
            // Only built-in compatibility rewrites participate in the model contract. Outbound rules stay downstream.
            compat?.applyRewrites(request)
            if (published != null && published != api.profile) check(request, published, HttpStatus.BAD_REQUEST, endpoint.id)
            adapt?.invoke()
            val status = if (publicModel == null) HttpStatus.BAD_REQUEST else HttpStatus.SERVICE_UNAVAILABLE
            if (recheckNative && supplier != api.profile) check(request, api.profile, status, endpoint.id)
            if (supplier == null || (adapt == null && publicName == endpoint.outboundModel && (supplier == published || supplier == api.profile))) return
            request.put("model", endpoint.outboundModel)
            check(request, supplier, status, endpoint.id)
        } finally {
            if (originalModel == null) request.remove("model") else request.set("model", originalModel)
        }
    }

    private fun check(request: ObjectNode, profile: String, status: HttpStatus, endpoint: String) {
        val schema = schemas.getValue(profile)
        val failure = schema.validate(request).firstOrNull() ?: return
        val path = failure.instanceLocation.toString()
        val field = if (failure.keyword == "required") "$path/${failure.property}" else path.ifEmpty { "/" }
        if (status == HttpStatus.SERVICE_UNAVAILABLE) {
            log.warn("endpoint_parameter_unavailable endpoint={} profile={} field={} rule={}", endpoint, profile, field, failure.keyword)
        }
        val scope = if (profile == PREPAID_TEXT) "Prepaid single text generation" else "Invalid request"
        throw RequestProfileRejection(profile, status, "$scope at $field (${failure.keyword})")
    }
}
