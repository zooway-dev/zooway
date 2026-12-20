package org.zooway.gateway.access

import org.zooway.common.access.BusinessPool
import org.zooway.common.access.WebSession
import org.zooway.common.catalog.GeminiAction
import org.zooway.common.config.HttpClientPools
import org.zooway.gateway.api.paths.ChatEndpoints
import org.zooway.gateway.config.GatewaySettings
import java.net.URI
import java.util.UUID
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.BodyExtractors
import org.springframework.web.reactive.function.BodyInserters
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono

@Component
internal class Playground(
    private val access: ManagedAccess,
    private val tickets: ModelTickets,
    pools: HttpClientPools,
    settings: GatewaySettings,
) {
    private val local = pools.internalClient().build()
    private val ticketTtl = settings.diagnosticMetadataTimeout.toMillis()

    fun send(exchange: ServerWebExchange, team: UUID): Mono<Void> {
        val session = exchange.getAttribute<WebSession>(WebSession::class.java.name)
            ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
        val request = exchange.request
        val path = ChatEndpoints.playgroundPath(request.uri.rawPath) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        val query = request.uri.rawQuery
        if (query != null && (query != "alt=sse" || ChatEndpoints.geminiAction(path) != GeminiAction.STREAM))
            throw ResponseStatusException(HttpStatus.BAD_REQUEST)
        if (request.headers.contentType?.isCompatibleWith(MediaType.APPLICATION_JSON) != true)
            throw ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
        val port = request.localAddress?.port ?: throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE)
        val uri = URI.create("http://127.0.0.1:$port$path" + if (query == null) "" else "?alt=sse")
        return access.playground(session, team, request.headers.getFirst(HttpHeaders.ACCEPT_LANGUAGE)).flatMap { identity ->
            val dispatch = ModelDispatch(identity, path, System.currentTimeMillis() + ticketTtl)
            tickets.withTicket(dispatch) { ticket ->
                local.post().uri(uri).contentType(MediaType.APPLICATION_JSON)
                    .headers { headers -> copyHeaders(request.headers, headers, ticket) }
                    .body(BodyInserters.fromDataBuffers(request.body))
                    .exchangeToMono { upstream -> relay(upstream, exchange.response) }
            }
        }
    }

    private fun copyHeaders(source: HttpHeaders, target: HttpHeaders, ticket: String) {
        target.setBearerAuth(ticket)
        // Never forward portal credentials, cookies or caller-selected internal headers.
        for (name in listOf(HttpHeaders.ACCEPT, HttpHeaders.ACCEPT_LANGUAGE, "anthropic-version", "anthropic-beta", BusinessPool.HEADER)) {
            source[name]?.let { target.addAll(name, it) }
        }
    }

    private fun relay(upstream: ClientResponse, response: ServerHttpResponse): Mono<Void> {
        response.statusCode = upstream.statusCode()
        val headers = upstream.headers().asHttpHeaders()
        response.headers.contentType = headers.contentType
        response.headers.cacheControl = "no-store"
        response.headers.set("X-Accel-Buffering", "no")
        headers.getFirst(HttpHeaders.RETRY_AFTER)?.let { response.headers.set(HttpHeaders.RETRY_AFTER, it) }
        // The outer page has its own request ID. The browser needs the inner billable ID after
        // GatewayRequestLifecycle writes the outer headers, including when the response is an error.
        response.beforeCommit {
            Mono.fromRunnable {
                for (name in listOf("X-Request-Id", "request-id")) {
                    headers.getFirst(name)?.let { response.headers.set(name, it) }
                }
            }
        }
        val buffers = upstream.body(BodyExtractors.toDataBuffers())
        return response.writeAndFlushWith(buffers.map { Mono.just(it) })
    }
}
