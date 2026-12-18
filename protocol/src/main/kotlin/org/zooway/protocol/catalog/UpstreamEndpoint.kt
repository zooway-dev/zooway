package org.zooway.protocol.catalog

import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.protocol.transport.OutboundHeaders
import org.zooway.protocol.transport.UpstreamProxy
import org.zooway.protocol.transport.upstreamEnvironment
import java.net.URI
import org.springframework.http.HttpHeaders
import reactor.core.publisher.Mono

internal interface NativeEndpointLookup {
    fun native(id: String, api: String, existing: Boolean = false): UpstreamEndpoint?
}

/** One schedulable model and credential, resolved for the requested API. */
class UpstreamEndpoint internal constructor(
    val id: String,
    val providerId: String,
    val model: String,
    val providerEndpointId: String?,
    val baseUrl: URI,
    val apiKeyEnv: String,
    val upstreamHeaders: OutboundHeaders,
    val proxy: UpstreamProxy,
    val auth: UpstreamAuth,
    val requestStreamUsage: Boolean?,
    val hideProviderInErrors: Boolean = false,
    val compat: RuntimeCatalog.Compat? = null,
    val requestPath: String? = null,
    val forbiddenRules: List<RuntimeCatalog.ForbiddenRule> = emptyList(),
    private val managedKey: String? = null,
    internal val authProvider: UpstreamAuthProvider = StaticKeyAuth,
) {
    val outboundModel: String get() = providerEndpointId ?: model
    internal fun staticKey(): String? = managedKey ?: staticEnvironmentKey(apiKeyEnv)
}

internal fun interface ChatAuthorization {
    fun apply(headers: HttpHeaders, uri: URI, body: ByteArray)
}

/** Bound with the endpoint. Access tokens and signatures are still obtained at send time. */
internal interface UpstreamAuthProvider {
    val methods: Set<UpstreamAuth>
    val defaultReference: String? get() = null
    fun baseUrl(url: URI, api: ChatApi?): URI = url
    fun validate(reference: String, url: URI, trustedBase: URI, proxy: UpstreamProxy)
    fun authorize(endpoint: UpstreamEndpoint): Mono<ChatAuthorization>
    fun failureStage(failure: Throwable): String = failure.javaClass.simpleName
}

internal object StaticKeyAuth : UpstreamAuthProvider {
    override val methods = setOf(UpstreamAuth.BEARER, UpstreamAuth.X_API_KEY, UpstreamAuth.GOOGLE_KEY)
    override fun validate(reference: String, url: URI, trustedBase: URI, proxy: UpstreamProxy) {
        requireNotNull(staticEnvironmentKey(reference)) { "Provider credential unavailable on this Protocol" }
    }

    override fun authorize(endpoint: UpstreamEndpoint): Mono<ChatAuthorization> = Mono.fromSupplier {
        val token = requireNotNull(endpoint.staticKey()) { "Provider credential unavailable on this Protocol" }
        ChatAuthorization { headers, _, _ ->
            when (endpoint.auth) {
                UpstreamAuth.BEARER -> headers.setBearerAuth(token)
                UpstreamAuth.X_API_KEY -> headers.set("x-api-key", token)
                UpstreamAuth.GOOGLE_KEY -> headers.set("x-goog-api-key", token)
                else -> error("Unexpected static authentication")
            }
        }
    }
}

internal fun staticEnvironmentKey(name: String): String? = upstreamEnvironment(name)?.takeIf { key ->
    key.isNotEmpty() && key.all { it.code in 33..126 }
}
