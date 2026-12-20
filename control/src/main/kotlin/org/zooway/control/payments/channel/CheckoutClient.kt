package org.zooway.control.payments.channel

import org.zooway.common.i18n.uiText
import org.zooway.control.config.PaymentCheckoutSettings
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
import org.apache.hc.core5.http.ContentType
import org.apache.hc.core5.http.io.entity.ByteArrayEntity
import org.apache.hc.core5.http.message.BasicNameValuePair
import org.apache.hc.core5.util.Timeout
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

@Component
internal class CheckoutClient(private val stripeEndpoint: URI, private val creemLive: URI, private val creemTest: URI,
                              private val json: JsonMapper) : AutoCloseable {
    @Autowired constructor(settings: PaymentCheckoutSettings, json: JsonMapper) : this(
        URI.create(paymentOrigin(settings.stripeOrigin) + "/v1/checkout/sessions"),
        URI.create(paymentOrigin(settings.creemOrigin) + "/v1/checkouts"),
        URI.create(paymentOrigin(settings.creemTestOrigin) + "/v1/checkouts"),json)

    private val deadline = ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name("checkout-deadline").factory())
        .apply { removeOnCancelPolicy = true }
    private val client = HttpClients.custom().disableRedirectHandling().disableAutomaticRetries().disableContentCompression()
        .disableCookieManagement().disableAuthCaching()
        .setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create().setMaxConnTotal(32).setMaxConnPerRoute(32)
            .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(Timeout.ofSeconds(3))
                .setSocketTimeout(Timeout.ofSeconds(6)).build()).build())
        .setDefaultRequestConfig(RequestConfig.custom().setConnectionRequestTimeout(Timeout.ofSeconds(3))
            .setResponseTimeout(Timeout.ofSeconds(6)).build()).build()

    fun stripe(order: CheckoutRequest, secret: String): CheckoutSession {
        val fields = mapOf("mode" to "payment", "metadata[order_id]" to order.orderId.toString(),
            "client_reference_id" to order.orderId.toString(), "success_url" to order.success, "cancel_url" to order.cancel,
            "line_items[0][quantity]" to "1", "line_items[0][price_data][currency]" to order.currency.lowercase(),
            "line_items[0][price_data][unit_amount]" to PaymentAmounts.minor(order.amount,order.currency).toString(),
            "line_items[0][price_data][product_data][name]" to uiText("payment.item"))
        val request = HttpPost(stripeEndpoint)
        request.setHeader("Authorization","Bearer $secret")
        request.setHeader("Idempotency-Key",order.orderId.toString())
        request.setHeader("Accept","application/json")
        request.entity = UrlEncodedFormEntity(fields.map { BasicNameValuePair(it.key,it.value) },UTF_8)
        val response = post(request, "Stripe")
        return session(response, "cs_", "url", "Stripe")
    }

    fun creem(order: CheckoutRequest, secret: String): CheckoutSession {
        val fields = linkedMapOf<String,Any>("product_id" to order.productId, "request_id" to order.orderId.toString(),
            "metadata" to mapOf("order_id" to order.orderId.toString()), "units" to 1, "success_url" to order.success)
        if (order.customerEmail.isNotEmpty()) fields["customer"] = mapOf("email" to order.customerEmail)
        val request = HttpPost(if (order.settings.testMode) creemTest else creemLive)
        request.setHeader("x-api-key", secret)
        request.setHeader("Accept", "application/json")
        request.entity = ByteArrayEntity(json.writeValueAsBytes(fields), ContentType.APPLICATION_JSON)
        val response = post(request, "Creem")
        val mode = response.path("mode").takeIf { it.isString }?.stringValue()
        if (!creemModeMatches(mode,order.settings.testMode)) unavailable("Creem")
        val reference = response.get("request_id")
        if (reference != null && (!reference.isString || reference.stringValue() != order.orderId.toString())) unavailable("Creem")
        if (response.has("product") && creemProductId(response.path("product")) != order.productId) unavailable("Creem")
        return session(response, "ch_", "checkout_url", "Creem")
    }

    private fun post(request: HttpPost, channel: String): JsonNode {
        // The same wall-clock deadline includes a pool wait, connection and any slow/trickling response.
        val timer = deadline.schedule({ request.cancel() },9L,TimeUnit.SECONDS)
        return try {
            client.execute(request) { response ->
                if (response.code !in 200..299) abort(request, channel)
                val entity = response.entity ?: unavailable(channel)
                val limit = 256 * 1024
                if (entity.contentLength > limit) abort(request, channel)
                val bytes = entity.content.readNBytes(limit + 1)
                if (bytes.size !in 1..limit) abort(request, channel)
                json.readTree(bytes)
            }
        } catch (_: Exception) { unavailable(channel) } finally { timer.cancel(false) }
    }

    private fun session(data: JsonNode, prefix: String, urlField: String, channel: String): CheckoutSession {
        val id = data.path("id").takeIf { it.isString }?.stringValue() ?: unavailable(channel)
        if (!id.startsWith(prefix) || id.length !in (prefix.length+1)..160 || id.any { it <= ' ' || it.isISOControl() })
            unavailable(channel)
        val url = data.path(urlField).takeIf { it.isString }?.stringValue() ?: unavailable(channel)
        val destination = try { httpsUrl(url).toASCIIString() } catch (_: ResponseStatusException) { unavailable(channel) }
        return CheckoutSession(id,destination)
    }

    private fun abort(request: HttpPost, channel: String): Nothing {
        request.cancel()
        unavailable(channel)
    }

    @PreDestroy
    override fun close() {
        client.close()
        deadline.shutdownNow()
    }

    private fun unavailable(channel: String): Nothing = throw ResponseStatusException(HttpStatus.BAD_GATEWAY,
        uiText("payment.checkout", channel))
}
