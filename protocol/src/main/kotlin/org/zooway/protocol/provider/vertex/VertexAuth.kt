package org.zooway.protocol.provider.vertex

import org.zooway.common.catalog.ChatApi
import org.zooway.protocol.catalog.ChatAuthorization
import org.zooway.protocol.catalog.UpstreamAuth
import org.zooway.protocol.catalog.UpstreamAuthProvider
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.llm.transport.text
import org.zooway.protocol.transport.ProviderHttpClients
import org.zooway.protocol.transport.UpstreamProxy
import org.zooway.protocol.transport.upstreamEnvironment
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.BodyInserters
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

private const val SCOPE = "https://www.googleapis.com/auth/cloud-platform"
private const val OAUTH = "https://oauth2.googleapis.com/token"
private const val CREDENTIALS = "GOOGLE_APPLICATION_CREDENTIALS"
private const val MAX_FILE_BYTES = 1024 * 1024

internal class VertexAuthFailure(stage: String) : IllegalStateException(stage)
internal class VertexAccessToken(val value: String, val expiresAt: Instant, val quotaProject: String?)

@Component
internal class VertexAuth(
    private val mapper: ObjectMapper,
    private val client: (UpstreamProxy) -> WebClient,
    private val env: (String) -> String?,
    private val userHome: Path,
) : UpstreamAuthProvider {
    @Autowired
    constructor(mapper: ObjectMapper, clients: ProviderHttpClients) : this(mapper, clients::clientFor, ::upstreamEnvironment, Path.of(System.getProperty("user.home")))

    private val tokens = ConcurrentHashMap<Pair<String, UpstreamProxy>, Mono<VertexAccessToken>>()

    override val methods = setOf(UpstreamAuth.GOOGLE_ADC)
    override val defaultReference = CREDENTIALS

    override fun baseUrl(url: URI, api: ChatApi?): URI {
        require(api == ChatApi.GEMINI || api == ChatApi.MESSAGES) { "Unsupported Vertex ADC protocol" }
        return vertexProjectBase(url, publisher = if (api == ChatApi.MESSAGES) "anthropic" else "google")
    }

    override fun validate(reference: String, url: URI, trustedBase: URI, proxy: UpstreamProxy) {
        val official = url.scheme == "https" && url.port in setOf(-1, 443) && isVertexHost(url.host.lowercase())
        val pinned = url.scheme == trustedBase.scheme && url.host.equals(trustedBase.host, true) && url.port == trustedBase.port &&
            (url.scheme == "https" || loopback(url.host))
        require(official || pinned) { "Vertex ADC requires a Google endpoint or an origin explicitly configured on this Protocol" }
        // Catalog refresh has its own thread. An attached service account has no local file to validate,
        // so confirm it can issue a token before opening the route. The first generation reuses this token.
        checked("ADC credential configuration") {
            val file = credentialFile(reference)
            if (file == null) accessToken(reference, proxy).block(Duration.ofSeconds(4))
            else prepare(file, proxy)
        }
    }

    override fun authorize(endpoint: UpstreamEndpoint): Mono<ChatAuthorization> =
        accessToken(endpoint.apiKeyEnv, endpoint.proxy).map { token ->
            ChatAuthorization { headers, _, _ ->
                headers.setBearerAuth(token.value)
                token.quotaProject?.let { headers.set("x-goog-user-project", it) }
            }
        }

    override fun failureStage(failure: Throwable): String = (failure as? VertexAuthFailure)?.message ?: super.failureStage(failure)

    fun accessToken(reference: String, proxy: UpstreamProxy): Mono<VertexAccessToken> {
        val selector = if (reference == "VERTEX_API_KEY") CREDENTIALS else reference
        return tokens.computeIfAbsent(selector to proxy) {
            Mono.fromCallable { checked("ADC credential configuration") { prepare(credentialFile(selector), proxy) } }
                .subscribeOn(Schedulers.boundedElastic()).flatMap { it }
                .cache({ token ->
                    val ttl = Duration.between(Instant.now(), token.expiresAt).toMillis().coerceAtLeast(0)
                    Duration.ofMillis(ttl - minOf(60_000, ttl / 10))
                }, { Duration.ofSeconds(1) }, { Duration.ZERO })
        }
    }

    private fun credentialFile(reference: String): Path? {
        val custom = reference != CREDENTIALS && reference != "VERTEX_API_KEY"
        val explicit = env(if (custom) reference else CREDENTIALS)?.takeIf(String::isNotBlank)
        if (custom && explicit == null) throw VertexAuthFailure("Missing ADC credential file reference")
        return explicit?.let(Path::of) ?: wellKnown().takeIf(Files::exists)
    }

    private fun prepare(file: Path?, proxy: UpstreamProxy): Mono<VertexAccessToken> {
        val quotaOverride = env("GOOGLE_CLOUD_QUOTA_PROJECT")?.takeIf(String::isNotBlank)
        if (file == null) return metadata(quotaProject(quotaOverride))
        val config = mapper.readTree(readFile(file))
        val quota = quotaProject(quotaOverride ?: config.text("quota_project_id"))
        return configured(config, client(proxy), quota)
    }

    private fun wellKnown(): Path {
        val dir = env("CLOUDSDK_CONFIG")?.takeIf(String::isNotBlank)?.let(Path::of)
            ?: env("APPDATA")?.takeIf(String::isNotBlank)?.let { Path.of(it, "gcloud") }
            ?: userHome.resolve(".config/gcloud")
        return dir.resolve("application_default_credentials.json")
    }

    private fun configured(config: JsonNode, http: WebClient, quota: String?): Mono<VertexAccessToken> =
        when (config.requiredText("type")) {
            "authorized_user" -> {
                val url = issuer(config.text("token_uri") ?: OAUTH, "oauth2")
                val form = mapOf("grant_type" to "refresh_token", "client_id" to config.requiredText("client_id"),
                    "client_secret" to config.requiredText("client_secret"), "refresh_token" to config.requiredText("refresh_token"))
                exchange(http, url, form, "OAuth refresh", quota)
            }
            "service_account" -> {
                val url = issuer(config.text("token_uri") ?: OAUTH, "oauth2")
                val jwt = assertion(config, url)
                exchange(http, url, mapOf("grant_type" to "urn:ietf:params:oauth:grant-type:jwt-bearer", "assertion" to jwt),
                    "OAuth service account", quota)
            }
            "external_account" -> federated(config, http, quota)
            "impersonated_service_account" -> {
                val source = config.path("source_credentials")
                if (source.text("type") !in setOf("authorized_user", "service_account", "external_account"))
                    throw VertexAuthFailure("Unsupported ADC impersonation source")
                val delegates = config.get("delegates")
                if (delegates != null && !delegates.isArray) throw VertexAuthFailure("Invalid ADC delegates")
                val names = delegates?.values().orEmpty().map { delegate ->
                    if (delegate.isNull) throw VertexAuthFailure("Invalid ADC delegates")
                    // Keep other type errors at the enclosing ADC configuration stage.
                    require(delegate.isString)
                    delegate.stringValue()
                }
                impersonate(config, http, configured(source, http, null), quota, names)
            }
            else -> throw VertexAuthFailure("Unsupported ADC credential type")
        }

    private fun assertion(config: JsonNode, url: URI): String {
        val header = mapper.createObjectNode().put("alg", "RS256").put("typ", "JWT")
        config.text("private_key_id")?.let { header.put("kid", it) }
        val now = Instant.now().epochSecond
        val claims = mapOf("iss" to config.requiredText("client_email"), "scope" to SCOPE, "aud" to url.toString(), "iat" to now, "exp" to now + 3600)
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val content = encoder.encodeToString(mapper.writeValueAsBytes(header)) + "." + encoder.encodeToString(mapper.writeValueAsBytes(claims))
        val pem = config.requiredText("private_key").trim().removePrefix("-----BEGIN PRIVATE KEY-----").removeSuffix("-----END PRIVATE KEY-----")
        val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.getMimeDecoder().decode(pem)))
        val signature = Signature.getInstance("SHA256withRSA")
        signature.initSign(key)
        signature.update(content.toByteArray(Charsets.US_ASCII))
        return content + "." + encoder.encodeToString(signature.sign())
    }

    private fun federated(config: JsonNode, http: WebClient, quota: String?): Mono<VertexAccessToken> {
        val source = config.path("credential_source")
        if (!source.hasNonNull("file") || source.has("environment_id") || source.has("executable") || source.has("url"))
            throw VertexAuthFailure("ADC federation requires a file-sourced subject token")
        val raw = readFile(Path.of(source.requiredText("file")))
        val format = source.path("format")
        val token = when (format.text("type") ?: "text") {
            "text" -> raw.toString(Charsets.UTF_8).trim()
            "json" -> mapper.readTree(raw).requiredText(format.requiredText("subject_token_field_name"))
            else -> throw VertexAuthFailure("Unsupported ADC subject token format")
        }
        if (token.isBlank()) throw VertexAuthFailure("Empty ADC subject token")
        val form = mutableMapOf("audience" to config.requiredText("audience"), "scope" to SCOPE,
            "grant_type" to "urn:ietf:params:oauth:grant-type:token-exchange", "requested_token_type" to "urn:ietf:params:oauth:token-type:access_token",
            "subject_token_type" to config.requiredText("subject_token_type"), "subject_token" to token)
        config.text("workforce_pool_user_project")?.let { form["options"] = mapper.writeValueAsString(mapOf("userProject" to it)) }
        if (config.hasNonNull("client_id") || config.hasNonNull("client_secret")) throw VertexAuthFailure("Unsupported ADC confidential federation client")
        val url = issuer(config.requiredText("token_url"), "sts")
        val exchanged = exchange(http, url, form, "STS exchange", quota)
        return if (config.hasNonNull("service_account_impersonation_url")) impersonate(config, http, exchanged, quota) else exchanged
    }

    private fun impersonate(config: JsonNode, http: WebClient, source: Mono<VertexAccessToken>, quota: String?,
                            delegates: List<String> = emptyList()): Mono<VertexAccessToken> {
        val url = issuer(config.requiredText("service_account_impersonation_url"), "iamcredentials")
        val lifetime = config.path("service_account_impersonation").path("token_lifetime_seconds").asLong(3600)
        if (lifetime !in 1..43200) throw VertexAuthFailure("Invalid ADC impersonation lifetime")
        val body = mapOf("scope" to listOf(SCOPE), "lifetime" to (lifetime.toString() + "s"), "delegates" to delegates)
        return source.flatMap { identity ->
            val request = http.post().uri(url).headers { it.setBearerAuth(identity.value) }.contentType(MediaType.APPLICATION_JSON).bodyValue(body)
            json(request, "IAM impersonation").map { result ->
                access(result.requiredText("accessToken"), Instant.parse(result.requiredText("expireTime")), quota)
            }
        }.onErrorMap { safe(it, "IAM impersonation") }
    }

    private fun exchange(http: WebClient, url: URI, values: Map<String, String>, stage: String, quota: String?): Mono<VertexAccessToken> {
        val form = BodyInserters.fromFormData(org.springframework.util.LinkedMultiValueMap<String, String>().apply { values.forEach(::add) })
        return json(http.post().uri(url).contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form), stage)
            .map { oauthToken(it, quota) }.onErrorMap { safe(it, stage) }
    }

    private fun metadata(quota: String?): Mono<VertexAccessToken> {
        val host = env("GCE_METADATA_HOST")?.takeIf(String::isNotBlank) ?: "metadata.google.internal"
        val url = URI.create("http://" + host + "/computeMetadata/v1/instance/service-accounts/default/token")
        if (url.host == null || url.rawUserInfo != null || url.rawQuery != null || url.rawFragment != null ||
            url.rawPath != "/computeMetadata/v1/instance/service-accounts/default/token") throw VertexAuthFailure("Invalid ADC metadata host")
        val request = client(UpstreamProxy()).get().uri(url).header("Metadata-Flavor", "Google")
        return json(request, "ADC metadata", metadata = true).map { oauthToken(it, quota) }.onErrorMap { safe(it, "ADC metadata") }
    }

    private fun json(request: WebClient.RequestHeadersSpec<*>, stage: String, metadata: Boolean = false): Mono<JsonNode> =
        request.exchangeToMono { response ->
            if (!response.statusCode().is2xxSuccessful || (metadata && response.headers().header("Metadata-Flavor").singleOrNull() != "Google"))
                response.releaseBody().then(Mono.error(VertexAuthFailure(stage + " HTTP " + response.statusCode().value())))
            else response.bodyToMono(ByteArray::class.java).map { mapper.readTree(it) }.switchIfEmpty(Mono.error { VertexAuthFailure(stage) })
        }.timeout(Duration.ofSeconds(if (metadata) 3 else 10)).onErrorMap { safe(it, stage) }

    private fun oauthToken(json: JsonNode, quota: String?): VertexAccessToken {
        if (!json.requiredText("token_type").equals("Bearer", true)) throw VertexAuthFailure("Invalid ADC token type")
        val seconds = json.path("expires_in").asLong(0)
        if (seconds <= 0) throw VertexAuthFailure("Invalid ADC token expiry")
        return access(json.requiredText("access_token"), Instant.now().plusSeconds(seconds), quota)
    }

    private fun access(value: String, expires: Instant, quota: String?): VertexAccessToken {
        if (value.any { it.code !in 33..126 } || expires <= Instant.now()) throw VertexAuthFailure("Invalid ADC bearer response")
        return VertexAccessToken(value, expires, quota)
    }

    private fun quotaProject(value: String?): String? {
        if (value != null && (value.isBlank() || value.any { it !in 'a'..'z' && it !in '0'..'9' && it != '-' }))
            throw VertexAuthFailure("Invalid ADC quota project")
        return value
    }

    private fun issuer(value: String, service: String): URI {
        val uri = URI.create(value)
        val host = uri.host?.lowercase() ?: throw VertexAuthFailure("Invalid ADC issuer")
        val google = host == service + ".googleapis.com" || (service == "sts" && host.startsWith("sts.") && host.endsWith(".rep.googleapis.com"))
        val pathOk = when (service) {
            "oauth2" -> uri.path == "/token"
            "sts" -> uri.path == "/v1/token"
            else -> uri.path.startsWith("/v1/projects/-/serviceAccounts/") && uri.path.endsWith(":generateAccessToken")
        }
        if (!pathOk || uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
            !(uri.scheme == "https" && google && uri.port in setOf(-1, 443) || loopback(host) && uri.scheme in setOf("http", "https")))
            throw VertexAuthFailure("Invalid ADC issuer")
        return uri
    }

    private fun readFile(path: Path): ByteArray = Files.newInputStream(path).use {
        val bytes = it.readNBytes(MAX_FILE_BYTES + 1)
        if (bytes.size > MAX_FILE_BYTES) throw VertexAuthFailure("ADC credential file too large")
        bytes
    }

    private fun JsonNode.requiredText(name: String): String = text(name)?.takeIf(String::isNotBlank)
        ?: throw VertexAuthFailure("Missing ADC field " + name)
    private fun loopback(host: String) = host.lowercase() in setOf("localhost", "127.0.0.1", "[::1]", "::1")
    private fun safe(error: Throwable, stage: String) = error as? VertexAuthFailure ?: VertexAuthFailure(stage)
    private fun <T> checked(stage: String, f: () -> T): T = try { f() } catch (error: Exception) { throw safe(error, stage) }
}
