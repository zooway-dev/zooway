package org.zooway.protocol.provider.azure

import org.zooway.common.catalog.AzureBinding
import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.protocol.catalog.ChatAuthorization
import org.zooway.protocol.catalog.UpstreamAuth
import org.zooway.protocol.catalog.UpstreamAuthProvider
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.transport.ProviderHttpClients
import org.zooway.protocol.transport.UpstreamProxy
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.BodyInserters
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.util.UriComponentsBuilder
import reactor.core.publisher.Mono
import tools.jackson.databind.JsonNode

/** A deployment restart rotates immutable identities and drops the entire process-local token cache. */
@Component
internal class AzureAuth(
    private val settings: AzureSettings,
    private val client: WebClient,
    private val clock: Clock,
    private val read: (String) -> String?,
) : UpstreamAuthProvider {
    // HttpClientPools disables retries and redirects. Always select DIRECT, never the inference proxy.
    @Autowired constructor(settings: AzureSettings, clients: ProviderHttpClients) : this(
        settings, clients.clientFor(UpstreamProxy()).mutate()
            .codecs { it.defaultCodecs().maxInMemorySize(65536) }.build(), Clock.systemUTC(), System::getenv,
    )

    override val methods = setOf(UpstreamAuth.AZURE_ENTRA)
    private data class Key(val identity: AzureSettings.Identity, val version: String) {
        val resource = if (version == AzureBinding.V1) "https://ai.azure.com/" else "https://cognitiveservices.azure.com/"
    }
    private val tokens = ConcurrentHashMap<Key, Exchange>()

    override fun validate(reference: String, url: URI, trustedBase: URI, proxy: UpstreamProxy) {
        require(AzureBinding.validOrigin(url) && url == trustedBase) { "Invalid Azure resource" }
        val identity = settings.identity(url.host, reference)
        if (identity.type == AzureSettings.Type.APPLICATION) secret(identity)
    }

    private fun secret(identity: AzureSettings.Identity) =
        requireNotNull(read(identity.secretEnv)?.takeIf(String::isNotBlank)) { "Azure application credential unavailable on this Protocol" }

    override fun authorize(endpoint: UpstreamEndpoint): Mono<ChatAuthorization> = Mono.defer {
        val binding = requireNotNull(endpoint.azure)
        require(binding.valid() && AzureBinding.validOrigin(endpoint.baseUrl))
        val key = Key(settings.identity(endpoint.baseUrl.host, binding.identity()), binding.version())
        val now = clock.instant().epochSecond
        val exchange = tokens.compute(key) { _, active -> if (active != null && active.refreshAt > now) active else Exchange(key) }
        requireNotNull(exchange).result
    }

    // The map operation publishes an unstarted Mono. Subscribers, including concurrent waiters, share one exchange.
    private inner class Exchange(val key: Key) {
        @Volatile var refreshAt = Long.MAX_VALUE
        @Volatile var revoked = false
        val result: Mono<ChatAuthorization> = Mono.defer {
            val started = clock.instant().epochSecond
            request(key).map { body -> token(body, started) }
        }.timeout(Duration.ofSeconds(5)).doOnError { tokens.remove(key, this) }.cache()

        private fun token(body: JsonNode, started: Long): ChatAuthorization {
            val value = body.path("access_token").asString("")
            require(body.path("token_type").asString("").equals("Bearer", true) &&
                value.isNotEmpty() && value.all { it.code in 33..126 }) { "Invalid Azure access token" }
            val lifetime = body.path("expires_in").asLong(-1)
            require(lifetime in 1L..86400L * 7)
            val expires = if (body.has("expires_on")) minOf(started + lifetime, body.path("expires_on").asLong(-1))
                else started + lifetime
            val now = clock.instant().epochSecond
            require(expires > now + 1 && !revoked) { "Expired or revoked Azure access token" }
            val remaining = expires - now
            refreshAt = expires - (remaining / 10).coerceIn(1, 60)
            return object : ChatAuthorization {
                override fun apply(headers: HttpHeaders, uri: URI, body: ByteArray) {
                    require(uri.host == key.identity.host && uri.scheme == "https" && uri.rawAuthority == uri.host)
                    // A renewal must not invalidate a still-valid token between authorize() and sending headers.
                    require(clock.instant().epochSecond < expires && !revoked) { "Azure access token expired or revoked" }
                    headers.setBearerAuth(value)
                }
                override fun rejected() { revoke() }
            }
        }

        fun revoke() {
            revoked = true
            tokens.remove(key, this)
        }
    }

    private fun request(key: Key): Mono<JsonNode> {
        val identity = key.identity
        val call = when (identity.type) {
            AzureSettings.Type.APPLICATION -> client.post()
                .uri(URI.create("https://login.microsoftonline.com/${identity.tenantId}/oauth2/v2.0/token"))
                .body(BodyInserters.fromFormData("grant_type", "client_credentials").with("client_id", identity.clientId)
                    .with("client_secret", secret(identity)).with("scope", key.resource + ".default"))
            AzureSettings.Type.MANAGED -> {
                val path = UriComponentsBuilder.fromUriString("http://169.254.169.254/metadata/identity/oauth2/token")
                    .queryParam("api-version", "2018-02-01").queryParam("resource", key.resource)
                if (identity.clientId.isNotEmpty()) path.queryParam("client_id", identity.clientId)
                client.get().uri(path.build().encode().toUri()).header("Metadata", "true")
            }
        }
        return call.exchangeToMono { response ->
            if (response.statusCode().value() == 200) response.bodyToMono(JsonNode::class.java)
            else response.releaseBody().then(Mono.error(IllegalStateException("Azure token exchange rejected")))
        }.switchIfEmpty(Mono.error(IllegalStateException("Empty Azure token response")))
    }

    fun retain(catalog: RuntimeCatalog) {
        if (tokens.isEmpty()) return
        val enabled = catalog.endpoints().filter { it.enabled() }.mapTo(mutableSetOf()) { it.providerId() }
        val active = catalog.providers().mapNotNull { provider ->
            if (provider.id() !in enabled) return@mapNotNull null
            val binding = catalog.outbound()?.providers()?.get(provider.id())?.providerAuth()?.azure() ?: return@mapNotNull null
            Triple(provider.baseUrl(), binding.identity(), binding.version())
        }.toSet()
        tokens.forEach { (key, exchange) ->
            if (Triple("https://" + key.identity.host, key.identity.alias, key.version) !in active) exchange.revoke()
        }
    }
}
