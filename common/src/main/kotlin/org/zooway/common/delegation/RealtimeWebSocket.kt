package org.zooway.common.delegation

import org.zooway.common.metrics.NodeMetrics
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshakeException
import io.netty.handler.codec.http.websocketx.WebSocketCloseStatus
import java.net.URI
import java.time.Duration
import java.util.Base64
import java.util.concurrent.TimeoutException
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.reactive.socket.CloseStatus
import org.springframework.web.reactive.socket.WebSocketMessage
import org.springframework.web.reactive.socket.WebSocketSession
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient
import org.springframework.web.reactive.socket.server.support.HandshakeWebSocketService
import org.springframework.web.reactive.socket.server.upgrade.ReactorNettyRequestUpgradeStrategy
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.util.UriComponentsBuilder
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks
import reactor.netty.http.client.HttpClient
import reactor.netty.http.client.WebsocketClientSpec
import reactor.netty.http.server.WebsocketServerSpec

/** Upgrade the caller only once its peer has accepted. The two directions have independent demand. */
object RealtimeWebSocket {
    private const val PUBLIC_SESSION = "org.zooway.realtime.publicSession"
    private const val DEADLINE_FIRED = "org.zooway.realtime.deadlineFired"

    // timeout cancels the relay before invoking its fallback. The timer can win while the wall
    // clock still reads the previous millisecond. Gateway and embedded Protocol share this exchange.
    fun deadlineSignal(exchange: ServerWebExchange, remaining: Duration): Mono<Long> =
        Mono.delay(remaining).doOnNext { exchange.attributes[DEADLINE_FIRED] = true }

    fun deadlineReached(exchange: ServerWebExchange, deadline: Long): Boolean =
        exchange.attributes[DEADLINE_FIRED] == true || System.currentTimeMillis() >= deadline

    fun decoratePublicSession(exchange: ServerWebExchange, decorate: (WebSocketSession) -> WebSocketSession) {
        exchange.attributes[PUBLIC_SESSION] = decorate
    }

    private const val MAX_FRAME = 8 * 1024 * 1024
    private val upgrade = HandshakeWebSocketService(ReactorNettyRequestUpgradeStrategy {
        WebsocketServerSpec.builder().maxFramePayloadLength(MAX_FRAME)
    })

    fun validate(exchange: ServerWebExchange) {
        val headers = exchange.request.headers
        val key = headers["Sec-WebSocket-Key"]?.singleOrNull()
        val validKey = try { key != null && Base64.getDecoder().decode(key).size == 16 }
        catch (_: IllegalArgumentException) { false }
        val hasUpgrade = headers[HttpHeaders.CONNECTION].orEmpty().any { line ->
            line.split(',').any { it.trim().equals("upgrade", ignoreCase = true) }
        }
        if (!hasUpgrade || !headers.upgrade.equals("websocket", true) || !validKey ||
            headers["Sec-WebSocket-Version"]?.singleOrNull() != "13") {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected a WebSocket upgrade")
        }
    }

    fun uri(origin: URI, path: String, parameter: String, value: String): URI =
        UriComponentsBuilder.fromUri(origin).scheme(if (origin.scheme == "https") "wss" else "ws")
            .replacePath(path).replaceQuery(null).queryParam(parameter, value).build().encode().toUri()

    fun frameGuard(ready: () -> Boolean): () -> Unit = {
        if (!ready()) throw RealtimeFrameError(CloseStatus.SERVICE_RESTARTED)
    }

    fun delegate(exchange: ServerWebExchange, origin: URI, endpoint: String, call: RealtimeCall, token: String, http: HttpClient,
                 guard: (() -> Unit)? = null): Mono<Void> {
        val relay = if (guard == null) null else { caller: WebSocketSession, peer: WebSocketSession, invalid: Sinks.One<CloseStatus> ->
            Mono.whenDelayError(pipe(caller,peer,{ guard(); null },invalid),pipe(peer,caller,null,invalid))
        }
        return open(exchange, uri(origin, "/internal/realtime", "endpoint", endpoint), call.headers().apply { setBearerAuth(token) },
            http, call.deadlineMs, relay)
    }

    fun open(exchange: ServerWebExchange, uri: URI, headers: HttpHeaders, client: HttpClient,
                      deadline: Long,
             frames: ((WebSocketSession, WebSocketSession, Sinks.One<CloseStatus>) -> Mono<Void>)? = null,
             onInvalid: (() -> Unit)? = null): Mono<Void> = Mono.defer {
        val remaining = deadline - System.currentTimeMillis()
        if (remaining <= 0) return@defer Mono.error(ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT))
        val socket = ReactorNettyWebSocketClient(client) { WebsocketClientSpec.builder().maxFramePayloadLength(MAX_FRAME) }
        socket.execute(uri, headers) { upstream ->
            val finished = Sinks.empty<Void>()
            val stop = Sinks.empty<Void>()
            exchange.response.statusCode = HttpStatus.SWITCHING_PROTOCOLS
            // Netty's server upgrade completes at HTTP 101 and subscribes to its frame handler separately.
            // Keep the client session until that handler finishes, and stop it if our deadline or shutdown cancels the client.
            upgrade.handleRequest(exchange) { session ->
                val downstream = exchange.getAttribute<(WebSocketSession) -> WebSocketSession>(PUBLIC_SESSION)?.invoke(session) ?: session
                val invalid = Sinks.one<CloseStatus>()
                val relay = frames?.invoke(downstream, upstream, invalid) ?: Mono.whenDelayError(
                    pipe(downstream, upstream, null, invalid), pipe(upstream, downstream, null, invalid))
                val reject = invalid.asMono().flatMap { status ->
                    onInvalid?.invoke()
                    Mono.whenDelayError(downstream.close(status), upstream.close(status))
                }
                val untilClosed = relay.then(Mono.never<Void>())
                // Netty handles close control frames outside receive(). Subscribe before either data pipe can complete.
                Mono.firstWithSignal(reject, closePeer(upstream, downstream), closePeer(downstream, upstream), untilClosed, stop.asMono())
                    .doOnSubscribe { NodeMetrics.socketOpened() }
                    .doFinally { NodeMetrics.socketClosed(); finished.tryEmitEmpty() }
            }.then(finished.asMono()).doFinally { stop.tryEmitEmpty() }
        }.timeout(deadlineSignal(exchange, Duration.ofMillis(remaining))).onErrorMap(Exception::class.java) { failure ->
            when (failure) {
                is ResponseStatusException -> failure
                is TimeoutException -> ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Realtime deadline reached")
                is WebSocketClientHandshakeException -> {
                    // A supplier credential failure belongs to the configured endpoint. Caller authorization is checked at Gateway.
                    val status = when (failure.response()?.status()?.code()) {
                        429 -> HttpStatus.TOO_MANY_REQUESTS
                        503 -> HttpStatus.SERVICE_UNAVAILABLE
                        504 -> HttpStatus.GATEWAY_TIMEOUT
                        else -> HttpStatus.BAD_GATEWAY
                    }
                    ResponseStatusException(status, "Realtime peer refused the upgrade")
                }
                else -> ResponseStatusException(HttpStatus.BAD_GATEWAY, "Realtime connection interrupted")
            }
        }
    }

    fun pipe(source: WebSocketSession, target: WebSocketSession, edit: ((WebSocketMessage) -> String?)?,
                     invalid: Sinks.One<CloseStatus>): Mono<Void> {
        val frames = source.receive().handle<WebSocketMessage> { frame, sink ->
            try {
                val rewritten = when (frame.type) {
                    WebSocketMessage.Type.TEXT, WebSocketMessage.Type.BINARY -> edit?.invoke(frame)
                    else -> null
                }
                sink.next(if (rewritten == null) frame.retain() else target.textMessage(rewritten))
            } catch (error: RealtimeFrameError) {
                // Signalling onError here would cancel Netty's inbound and drop TCP before the peer received its close frame.
                invalid.tryEmitValue(error.closeStatus)
            }
        }
        return target.send(frames)
    }

    private fun closePeer(source: WebSocketSession, target: WebSocketSession): Mono<Void> =
        source.closeStatus().defaultIfEmpty(CloseStatus.GOING_AWAY).flatMap { original ->
            val status = if (WebSocketCloseStatus.isValidStatusCode(original.code)) original else CloseStatus.GOING_AWAY
            if (target.isOpen) target.close(status) else Mono.empty()
        }
}

class RealtimeFrameError(val closeStatus: CloseStatus) : RuntimeException("Invalid Realtime event")
