package org.zooway.control.turnstile

import org.zooway.common.i18n.uiText
import jakarta.annotation.PreDestroy
import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.apache.hc.client5.http.classic.methods.HttpPost
import org.apache.hc.client5.http.config.ConnectionConfig
import org.apache.hc.client5.http.config.RequestConfig
import org.apache.hc.client5.http.entity.UrlEncodedFormEntity
import org.apache.hc.client5.http.impl.classic.HttpClients
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder
import org.apache.hc.core5.http.message.BasicNameValuePair
import org.apache.hc.core5.util.Timeout
import org.springframework.core.env.Environment
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.json.JsonMapper

@Component
internal class TurnstileClient(env: Environment, private val json: JsonMapper) {
    // Only process configuration may select a test origin. Neither portal input nor admin settings can set this URL.
    private val endpoint = URI.create(env.getProperty("control.turnstile.siteverify-url",
        "https://challenges.cloudflare.com/turnstile/v0/siteverify")).also {
        require(it.scheme == "https" && it.host != null && it.rawUserInfo == null && it.rawFragment == null &&
            it.rawQuery == null && it.rawPath == "/turnstile/v0/siteverify") { "Invalid Turnstile HTTPS siteverify endpoint" }
    }
    private val deadline = ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name("turnstile-deadline").factory())
        .apply { removeOnCancelPolicy = true }
    private val client = HttpClients.custom().disableRedirectHandling().disableAutomaticRetries().disableContentCompression()
        .disableAuthCaching().disableCookieManagement().setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create()
            .setMaxConnTotal(24).setMaxConnPerRoute(24).setDefaultConnectionConfig(ConnectionConfig.custom()
                .setConnectTimeout(Timeout.ofSeconds(3)).setSocketTimeout(Timeout.ofSeconds(5)).build()).build())
        .setDefaultRequestConfig(RequestConfig.custom().setConnectionRequestTimeout(Timeout.ofSeconds(3))
            .setResponseTimeout(Timeout.ofSeconds(5)).build()).build()

    fun verify(secret: String, token: String, hostnames: List<String>): Boolean {
        val request = HttpPost(endpoint)
        request.entity = UrlEncodedFormEntity(listOf(BasicNameValuePair("secret", secret), BasicNameValuePair("response", token)), UTF_8)
        val timer = deadline.schedule({ request.cancel() }, 5, TimeUnit.SECONDS)
        return try {
            client.execute(request) { response ->
                val entity = response.entity
                if (response.code != 200 || entity == null || entity.contentLength > 65_536) abort(request)
                val bytes = entity.content.readNBytes(65_537)
                if (bytes.size !in 1..65_536) abort(request)
                val body = json.readTree(bytes)
                val ok = body.path("success")
                val hostname = body.path("hostname").takeIf { it.isString }?.stringValue()?.lowercase()
                ok.isBoolean && ok.booleanValue() && (hostnames.isEmpty() || hostname in hostnames)
            }
        } catch (_: Exception) {
            throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, uiText("turnstile.unavailable"))
        } finally {
            timer.cancel(false)
        }
    }

    private fun abort(request: HttpPost): Nothing {
        request.cancel()
        throw java.io.IOException("Unexpected siteverify response")
    }

    @PreDestroy
    fun stop() {
        client.close()
        deadline.shutdownNow()
    }
}
