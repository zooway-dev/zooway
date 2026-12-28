package org.zooway.common.observability.reporting

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import org.springframework.web.util.UriUtils
import reactor.adapter.JdkFlowAdapter
import reactor.core.publisher.Mono

internal class LogReportTransport(private val base: URI, private val role: String, private val token: String, private val grant: org.zooway.common.slots.SlotGrant? = null) : AutoCloseable {
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
        .followRedirects(HttpClient.Redirect.NEVER).build()

    fun segmentUri(instance: String, stream: String, segment: String): URI =
        URI.create("${base.toASCIIString().trimEnd('/')}/internal/observability/logs/$role/${UriUtils.encode(instance, UTF_8)}/$stream/$segment")

    data class Position(val offset: Long, val completeLines: Boolean)

    fun confirmed(uri: URI, observed: Long?): Position {
        val response = send(request(uri, observed).method("HEAD", HttpRequest.BodyPublishers.noBody()))
        val lines = response.headers().firstValue("Upload-Framing").orElse("") == "jsonl"
        if (response.statusCode() == 404) return Position(0, lines)
        if (response.statusCode() !in setOf(200, 204)) throw ReportStatus(response.statusCode())
        return Position(offset(response), lines)
    }

    fun put(uri: URI, start: Long, bytes: ByteArray, length: Int, observed: Long?): Long {
        // The file read owns this array. Give each subscription its own cursor on the frozen prefix
        // instead of copying the batch into the JDK byte-array publisher's intermediate chunks.
        val content = Mono.fromSupplier { ByteBuffer.wrap(bytes, 0, length).asReadOnlyBuffer() }
        val body = HttpRequest.BodyPublishers.fromPublisher(JdkFlowAdapter.publisherToFlowPublisher(content), length.toLong())
        val response = send(request(uri, observed).header("Upload-Offset", start.toString())
            .header("Content-Type", "application/octet-stream").PUT(body))
        if (response.statusCode() != 204) {
            if (response.statusCode() != 409) throw ReportStatus(response.statusCode())
            throw ReportStatus(409, offset(response), response.headers().firstValue("Upload-Verify-Start").orElse("").toLongOrNull(),
                response.headers().firstValue("Upload-Verify-End").orElse("").toLongOrNull())
        }
        return offset(response)
    }

    private fun request(uri: URI, observed: Long?) = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5))
        .header("Authorization", "Bearer $token").apply {
            if (grant != null && uri.path.substringBeforeLast('/').endsWith("/${grant.instance()}/billing")) header(org.zooway.common.slots.SlotGrant.HEADER,grant.fence())
            if (observed != null) header("Upload-Observed-Length", observed.toString())
        }

    private fun send(request: HttpRequest.Builder): HttpResponse<*> {
        val response = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream())
        response.body().close()
        return response
    }

    private fun offset(response: HttpResponse<*>): Long =
        response.headers().allValues("Upload-Offset").singleOrNull()?.toLongOrNull()?.takeIf { it >= 0 }
            ?: throw IOException("Invalid Upload-Offset")

    override fun close() = client.shutdownNow()
}

internal class ReportStatus(val status: Int, val durable: Long? = null,
                            val verifyStart: Long? = null, val verifyEnd: Long? = null) : IOException()
