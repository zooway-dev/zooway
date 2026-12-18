package org.zooway.gateway.observability

import org.zooway.common.config.PORTAL_API_PREFIX
import org.zooway.common.config.inferenceCaptureEnabled
import org.zooway.gateway.api.paths.ModelEndpoints

import org.zooway.common.access.AccessSnapshot
import org.zooway.common.catalog.InferenceApi
import org.zooway.common.delegation.REALTIME_API
import org.zooway.common.delegation.RealtimeWebSocket
import org.zooway.common.media.MediaApi
import org.zooway.common.observability.AttemptRef
import org.zooway.common.observability.reporting.capture.InferenceLog
import org.zooway.common.observability.reporting.capture.ArchiveLog
import java.util.concurrent.atomic.AtomicLong
import org.reactivestreams.Publisher
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.server.reactive.ServerHttpRequestDecorator
import org.springframework.http.server.reactive.ServerHttpResponseDecorator
import org.springframework.web.reactive.socket.WebSocketMessage
import org.springframework.web.reactive.socket.WebSocketSession
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono

/** Archives the bytes consumed or produced at the authenticated public boundary once in either deployment mode. */
internal class GatewayArchive(private val api: String, private val ref: AttemptRef, private val client: AccessSnapshot.Client) {
    private fun artifact(kind: String, mime: String?, filename: String? = null, frame: Long? = null) =
        ArchiveLog("gateway", ref, client.teamId(), client.userId(), client.keyId(), api, kind, mime, filename, frame)

    fun captureFile(bytes: Flux<DataBuffer>, filename: String, mime: String?): Flux<DataBuffer> =
        capture(bytes, "batch_upload", mime, filename)

    private fun capture(bytes: Flux<DataBuffer>, kind: String, mime: String?, filename: String? = null): Flux<DataBuffer> =
        Flux.defer {
            val item = artifact(kind, mime, filename)
            bytes.doOnNext { item.buffer(it) }.doOnComplete(item::finish)
        }

    private fun http(exchange: ServerWebExchange, errorsOnly: Boolean): ServerWebExchange {
        val original = exchange.request
        val batch = api == "files" || api == "batches"
        val upload = api == "files" && original.method == HttpMethod.POST && original.path.pathWithinApplication().value() == ModelEndpoints.FILES
        // The multipart reader provides the actual uploaded file separately, free of MIME framing.
        val input = if (errorsOnly || upload || original.method != HttpMethod.POST) original else object : ServerHttpRequestDecorator(original) {
            override fun getBody() = capture(super.getBody(), if (batch) "batch_request" else "media_request", mime(headers))
        }
        val download = api == "files" && original.path.pathWithinApplication().value().endsWith("/content")
        val kind = if (download) "batch_download" else if (batch) "batch_response" else "media_response"
        val output = object : ServerHttpResponseDecorator(exchange.response) {
            override fun writeWith(body: Publisher<out DataBuffer>): Mono<Void> {
                if (errorsOnly && statusCode?.isError != true) return super.writeWith(body)
                val item = artifact(kind, mime(headers))
                return super.writeWith(Flux.from(body).doOnNext { item.buffer(it) }).doOnSuccess { item.finish() }
            }

            override fun writeAndFlushWith(body: Publisher<out Publisher<out DataBuffer>>): Mono<Void> {
                if (errorsOnly && statusCode?.isError != true) return super.writeAndFlushWith(body)
                val item = artifact(kind, mime(headers))
                val groups = Flux.from(body).map { group -> Flux.from(group).doOnNext { item.buffer(it) } }
                return super.writeAndFlushWith(groups).doOnSuccess { item.finish() }
            }
        }
        return exchange.mutate().request(input).response(output).build()
    }

    private fun session(original: WebSocketSession): WebSocketSession = object : WebSocketSession by original {
        // The two independent receive/send subscriptions can observe frames concurrently on one connection.
        private val nextFrame = AtomicLong()

        override fun receive() = original.receive().doOnNext { record(it, "realtime_input") }
        override fun send(messages: Publisher<WebSocketMessage>) = original.send(Flux.from(messages).doOnNext { record(it, "realtime_output") })

        private fun record(message: WebSocketMessage, kind: String) {
            val mime = when (message.type) {
                WebSocketMessage.Type.TEXT -> "application/json"
                WebSocketMessage.Type.BINARY -> "application/octet-stream"
                else -> return
            }
            artifact(kind, mime, frame = nextFrame.getAndIncrement()).buffer(message.payload, final = true)
        }
    }

    companion object {
        private val apis = MediaApi.entries.map { it.id }.toSet() + InferenceApi.IDS + setOf("media-task", "media-batches", "files", "batches", REALTIME_API)
        private val attribute = GatewayArchive::class.java.name
        private fun mime(headers: HttpHeaders) = headers.getFirst(HttpHeaders.CONTENT_TYPE)?.substringBefore(';')?.take(127)
        fun from(exchange: ServerWebExchange): GatewayArchive? = exchange.getAttribute(attribute)

        fun attach(exchange: ServerWebExchange, attempts: GatewayAttempts, client: AccessSnapshot.Client, captureMode: String): ServerWebExchange {
            if (!InferenceLog.enabled || !inferenceCaptureEnabled(captureMode) || attempts.api !in apis) return exchange
            val archive = GatewayArchive(attempts.api, attempts.current, client)
            // Files and audio can span hours. In error mode keep the actual HTTP rejection, never buffer an upload or recording.
            if (captureMode == "errors-only")
                return if (attempts.api == REALTIME_API) exchange else archive.http(exchange, errorsOnly = true)
            exchange.attributes[attribute] = archive
            val manifest = "$PORTAL_API_PREFIX/account/teams/${client.teamId()}/archives?requestId=${attempts.current.requestId()}"
            exchange.response.headers.add(HttpHeaders.LINK, "<$manifest>; rel=\"collection\"")
            if (attempts.api != REALTIME_API) return archive.http(exchange, errorsOnly = false)
            RealtimeWebSocket.decoratePublicSession(exchange, archive::session)
            return exchange
        }
    }
}
