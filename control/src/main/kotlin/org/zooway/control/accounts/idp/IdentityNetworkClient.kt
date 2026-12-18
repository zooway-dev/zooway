package org.zooway.control.accounts.idp

import org.zooway.control.http.badInput
import org.zooway.control.http.unauthorized
import jakarta.annotation.PreDestroy
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Base64
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import org.apache.hc.client5.http.DnsResolver
import org.apache.hc.client5.http.classic.methods.HttpGet
import org.apache.hc.client5.http.classic.methods.HttpPost
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase
import org.apache.hc.client5.http.config.ConnectionConfig
import org.apache.hc.client5.http.config.RequestConfig
import org.apache.hc.client5.http.entity.UrlEncodedFormEntity
import org.apache.hc.client5.http.impl.classic.HttpClients
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder
import org.apache.hc.core5.http.ContentType
import org.apache.hc.core5.http.io.entity.StringEntity
import org.apache.hc.core5.http.message.BasicNameValuePair
import org.apache.hc.core5.util.Timeout
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.core.env.Environment
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

@Component
internal class IdentityNetworkClient(val endpoints: IdentityEndpoints, tls: SSLContext) {
    @Autowired constructor(endpoints: IdentityEndpoints) : this(endpoints, SSLContext.getDefault())
    constructor(env: Environment, tls: SSLContext = SSLContext.getDefault()) : this(IdentityEndpoints(env), tls)

    private val deadlines = ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name("identity-http-timeout").factory())
        .apply { removeOnCancelPolicy = true }
    private val client = HttpClients.custom().disableRedirectHandling().disableAutomaticRetries().disableCookieManagement()
        .disableContentCompression().disableAuthCaching().setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create()
            .setDnsResolver(object : DnsResolver {
                override fun resolve(host: String) =
                    endpoints.checkedAddresses(InetAddress.getAllByName(host)).toTypedArray()
                override fun resolveCanonicalHostname(host: String) = host
            }).setTlsSocketStrategy(ClientTlsStrategyBuilder.create().setSslContext(tls).buildClassic())
            .setMaxConnTotal(32).setMaxConnPerRoute(16)
            .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(Timeout.ofSeconds(3))
                .setSocketTimeout(Timeout.ofSeconds(5)).build()).build())
        .setDefaultRequestConfig(RequestConfig.custom().setConnectionRequestTimeout(Timeout.ofSeconds(3))
            .setResponseTimeout(Timeout.ofSeconds(5)).build()).build()

    fun getJson(uri: URI): JsonNode = execute(HttpGet(endpoints.https(uri.toASCIIString())))

    fun postForm(uri: URI, fields: Map<String,String>, basic: Pair<String,String>? = null,
                 rawBasic: Boolean = false): JsonNode {
        val request = HttpPost(endpoints.https(uri.toASCIIString()))
        request.entity = UrlEncodedFormEntity(fields.map { BasicNameValuePair(it.key,it.value) }, UTF_8)
        if (basic != null) {
            val credentials = if (rawBasic) basic.first + ":" + basic.second else
                URLEncoder.encode(basic.first, UTF_8) + ":" + URLEncoder.encode(basic.second, UTF_8)
            request.setHeader("Authorization", "Basic " + Base64.getEncoder().encodeToString(credentials.toByteArray(UTF_8)))
        }
        return execute(request)
    }

    /** GitHub's authenticated email endpoint returns a JSON array, with the same login response bound. */
    fun loginArray(uri: URI, headers: Map<String,String>): JsonNode =
        execute(jsonRequest(uri, headers, null), arrayResponse = true)

    fun directoryJson(uri: URI, headers: Map<String,String>, body: Map<String,Any>?): JsonNode {
        // Cursors and vendor-mandated query credentials can exceed the login URL limit. Validate
        // the same authority and path without putting the credential into a validation exception.
        if (uri.rawFragment != null || (uri.rawQuery?.length ?: 0) > 65536) badInput("Invalid directory request target.")
        return execute(jsonRequest(uri, headers, body), directory = true)
    }

    fun loginJson(uri: URI, headers: Map<String,String>, body: Map<String,Any>?,
                  rejectedCode: (JsonNode) -> Boolean = { false }): JsonNode {
        if (uri.rawFragment != null || (uri.rawQuery?.length ?: 0) > 32768) badInput("Invalid login request target.")
        return execute(jsonRequest(uri, headers, body), rejectedCode = rejectedCode)
    }

    private fun jsonRequest(uri: URI, headers: Map<String,String>, body: Map<String,Any>?): HttpUriRequestBase {
        endpoints.https(uri.toASCIIString().substringBefore('?'))
        val request = if (body == null) HttpGet(uri) else HttpPost(uri).apply {
            entity = StringEntity(JsonMapper.shared().writeValueAsString(body), ContentType.APPLICATION_JSON)
        }
        headers.forEach(request::setHeader)
        return request
    }

    private fun execute(request: HttpUriRequestBase, directory: Boolean = false, arrayResponse: Boolean = false,
                        rejectedCode: (JsonNode) -> Boolean = { false }): JsonNode {
        if (!request.containsHeader("Accept")) request.setHeader("Accept","application/json")
        val limit = if (directory) DIRECTORY_MAX_BYTES else MAX_BYTES
        val deadline = deadlines.schedule({ request.cancel() }, 10, TimeUnit.SECONDS)
        try {
            return client.execute(request) { response ->
                if (directory && response.code == 429) {
                    request.cancel()
                    throw ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Directory provider rate limit reached.")
                }
                val deniedGrant = !directory && request is HttpPost && response.code == 400
                if (response.code !in 200..299 && !deniedGrant) { request.cancel(); unavailable() }
                val body = response.entity ?: invalidResponse(deniedGrant)
                if (body.contentLength > limit) { request.cancel(); tooLarge(directory) }
                val bytes = body.content.readNBytes(limit + 1)
                if (bytes.size > limit) { request.cancel(); tooLarge(directory) }
                val document = try { JsonMapper.shared().readTree(bytes) }
                    catch (_: JacksonException) { invalidResponse(deniedGrant) }
                val result = document?.takeIf { if (arrayResponse && !deniedGrant) it.isArray else it.isObject }
                    ?: invalidResponse(deniedGrant)
                if (deniedGrant) {
                    val error = result.get("error")
                    if (error != null && error.isString && error.stringValue() == "invalid_grant" || rejectedCode(result)) unauthorized()
                    unavailable()
                }
                result
            }
        } catch (e: ResponseStatusException) {
            throw e
        } catch (_: Exception) {
            unavailable()
        } finally {
            deadline.cancel(false)
        }
    }

    @PreDestroy fun close() { client.close(); deadlines.shutdownNow() }

    companion object {
        private const val MAX_BYTES = 256 * 1024
        private const val DIRECTORY_MAX_BYTES = 2 * 1024 * 1024
        private fun tooLarge(directory: Boolean): Nothing {
            if (directory) throw DirectoryResponseTooLarge()
            unavailable()
        }
        private fun unavailable(): Nothing = throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "Identity provider did not return a usable response.")
        private fun invalidResponse(deniedGrant: Boolean): Nothing {
            if (deniedGrant) unavailable()
            throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "Identity provider returned an invalid JSON response.")
        }
    }
}

internal class DirectoryResponseTooLarge : ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
    "Directory response exceeds 2 MiB. Narrow the sync scope or split the department into smaller subdepartments.")
