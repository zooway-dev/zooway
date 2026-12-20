package org.zooway.control.http.outbound

import org.zooway.common.i18n.uiText
import org.zooway.common.i18n.UiLanguage
import org.zooway.control.http.badInput
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.zip.GZIPInputStream
import javax.net.ssl.SSLContext
import org.apache.hc.client5.http.DnsResolver
import org.apache.hc.client5.http.classic.methods.HttpGet
import org.apache.hc.client5.http.classic.methods.HttpPost
import org.apache.hc.client5.http.config.ConnectionConfig
import org.apache.hc.client5.http.config.RequestConfig
import org.apache.hc.client5.http.impl.classic.HttpClients
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder
import org.apache.hc.core5.io.CloseMode
import org.apache.hc.core5.http.ContentType
import org.apache.hc.core5.http.io.entity.ByteArrayEntity
import org.apache.hc.core5.util.Timeout
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

/** Operator-configured public HTTPS. Each business caller owns its own admission budget and connection pool. */
internal class PublicHttpsClient(origins: Set<String>?, private val timeoutSeconds: Long, testLoopback: Boolean = false,
                                tls: SSLContext = SSLContext.getDefault()) : AutoCloseable {
    private val allowed = origins?.map { value ->
        val uri = parse(value)
        require(uri.rawPath in setOf("", "/") && uri.rawQuery == null) { "Expected an exact HTTPS origin" }
        origin(uri)
    }?.toSet()
    // Test exceptions only apply to loopback reached via an explicitly listed origin.
    private val loopbackHosts = if (testLoopback) allowed.orEmpty().map { URI(it).host.removeSurrounding("[", "]") }.toSet() else emptySet()
    private val workers = ThreadPoolExecutor(0,16,30,TimeUnit.SECONDS,SynchronousQueue(),
        Thread.ofVirtual().name("public-https-",0).factory())
    private val timeout = Timeout.ofSeconds(timeoutSeconds)
    private val client = HttpClients.custom().disableRedirectHandling().disableAutomaticRetries().disableContentCompression()
        .disableCookieManagement().disableAuthCaching().setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create()
            .setDnsResolver(object : DnsResolver {
                override fun resolve(host: String) = addresses(host)
                override fun resolveCanonicalHostname(host: String) = host
            }).setTlsSocketStrategy(ClientTlsStrategyBuilder.create().setSslContext(tls).buildClassic())
            .setMaxConnTotal(16).setMaxConnPerRoute(16).setDefaultConnectionConfig(ConnectionConfig.custom()
                .setConnectTimeout(timeout).setSocketTimeout(timeout).build()).build())
        .setDefaultRequestConfig(RequestConfig.custom().setConnectionRequestTimeout(timeout).setResponseTimeout(timeout).build()).build()

    /** Validates config without an HTTP request. Socket establishment repeats the same DNS check. */
    fun validate(url: String) {
        val uri = target(url)
        timed({}) { addresses(uri.host) }
    }

    private fun target(value: String): URI {
        val uri = parse(value)
        if (allowed != null && origin(uri) !in allowed) badInput(uiText("https.origin"))
        return uri
    }

    private fun addresses(name: String): Array<InetAddress> {
        val host = name.removeSurrounding("[", "]").lowercase()
        val result = InetAddress.getAllByName(host)
        if (result.isEmpty() || result.any { !publicAddress(it) && !(it.isLoopbackAddress && host in loopbackHosts) })
            badInput(uiText("https.address"))
        return result
    }

    fun fetch(url: String, wireLimit: Int, decodedLimit: Int = wireLimit, postJson: ByteArray? = null): ByteArray {
        require(wireLimit > 0 && decodedLimit > 0)
        val uri = target(url)
        val request = if (postJson == null) HttpGet(uri) else HttpPost(uri).apply {
            entity = ByteArrayEntity(postJson,ContentType.APPLICATION_JSON)
        }
        request.setHeader("Accept","application/json")
        request.setHeader("Accept-Encoding","gzip")
        return timed({ request.cancel() }) {
            // HttpClient may bypass DnsResolver for a numeric address. This check shares the same total deadline.
            val host = uri.host.removeSurrounding("[", "]")
            if (host.contains(':') || host.all { it in '0'..'9' || it == '.' }) addresses(host)
            client.execute(request) { response ->
                if (response.code !in 200..299) {
                    request.cancel()
                    unavailable(uiText("https.status", response.code))
                }
                val entity = response.entity ?: return@execute byteArrayOf()
                if (entity.contentLength > wireLimit) {
                    request.cancel()
                    unavailable(uiText("https.transfer"))
                }
                val bytes = entity.content.readNBytes(wireLimit + 1)
                if (bytes.size > wireLimit) { request.cancel(); unavailable(uiText("https.transfer")) }
                val decoded = when (response.getFirstHeader("Content-Encoding")?.value?.lowercase()) {
                    null, "", "identity" -> bytes
                    "gzip" -> GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readNBytes(decodedLimit + 1) }
                    else -> unavailable(uiText("https.encoding"))
                }
                if (decoded.size > decodedLimit) unavailable(uiText("https.decoded"))
                decoded
            }
        }
    }

    // Native DNS may outlive a request cancellation. Bound the caller's total wait and cap those workers as well.
    private fun <T> timed(cancel: () -> Unit, task: () -> T): T {
        val language = UiLanguage.current()
        val future = try { workers.submit(Callable { language.inContext(task) }) }
            catch (_: RejectedExecutionException) { unavailable(uiText("https.queue")) }
        try {
            return future.get(timeoutSeconds,TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            cancel(); future.cancel(true); unavailable(uiText("https.timeout"))
        } catch (_: InterruptedException) {
            cancel(); future.cancel(true); Thread.currentThread().interrupt(); unavailable(uiText("https.aborted"))
        } catch (failure: ExecutionException) {
            val cause = failure.cause
            if (cause is ResponseStatusException) throw cause
            unavailable(uiText("https.failed"))
        }
    }

    override fun close() { client.close(CloseMode.IMMEDIATE); workers.shutdownNow() }

    companion object {
        private fun parse(value: String): URI {
            val invalid = uiText("https.url")
            if (value.length !in 1..4096 || value.any { it.code <= 32 || it == '\\' }) badInput(invalid)
            val uri = try { URI(value) } catch (_: Exception) { badInput(invalid) }
            if (!uri.scheme.equals("https",true) || uri.host == null || uri.rawUserInfo != null || uri.rawFragment != null ||
                '%' in uri.host || uri.port != -1 && uri.port !in 1..65535) badInput(invalid)
            return uri
        }
        private fun origin(uri: URI) = "https://" + uri.host.lowercase() + if (uri.port in setOf(-1,443)) "" else ":${uri.port}"
        private fun unavailable(reason: String): Nothing = throw ResponseStatusException(HttpStatus.BAD_GATEWAY,reason)
        private fun publicAddress(address: InetAddress): Boolean {
            if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
                address.isSiteLocalAddress || address.isMulticastAddress) return false
            val b = address.address.map { it.toInt() and 255 }
            if (b.size == 4) return !(b[0] == 0 || b[0] >= 224 || b[0] == 100 && b[1] in 64..127 ||
                b[0] == 192 && b[1] == 0 && b[2] in setOf(0,2) || b[0] == 192 && b[1] == 88 && b[2] == 99 ||
                b[0] == 198 && b[1] in 18..19 || b.take(3) in setOf(listOf(198,51,100),listOf(203,0,113)) ||
                b == listOf(168,63,129,16))
            return b[0] in 0x20..0x3f && !(b[0] == 0x20 && (b[1] == 2 || b[1] == 1 && b[2] <= 1 ||
                b.take(4) == listOf(0x20,1,0x0d,0xb8)))
        }
    }
}
