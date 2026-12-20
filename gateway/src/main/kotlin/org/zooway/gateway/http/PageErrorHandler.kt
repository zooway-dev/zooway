package org.zooway.gateway.http

import org.zooway.common.http.PageResponse
import org.zooway.common.i18n.UiLanguage
import org.springframework.http.HttpHeaders
import org.zooway.common.access.paymentCallbackPath
import org.zooway.common.access.financialDownloadPath
import org.zooway.common.access.SCIM_MEDIA
import org.zooway.common.access.scimError
import org.zooway.common.access.scimPath
import org.zooway.common.config.isPublicPageApi
import io.netty.handler.timeout.TimeoutException as NettyTimeout
import org.slf4j.LoggerFactory
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR
import org.springframework.core.annotation.Order
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.ErrorResponse
import org.springframework.web.reactive.function.client.WebClientRequestException
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebExceptionHandler
import reactor.core.publisher.Mono
import tools.jackson.databind.ObjectMapper
import java.io.IOException
import java.util.concurrent.TimeoutException

@Component
@Order(-2)
internal class PageErrorHandler(private val mapper: ObjectMapper) : WebExceptionHandler {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun handle(exchange: ServerWebExchange, error: Throwable): Mono<Void> {
        val response = exchange.response
        if (response.isCommitted || !isPublicPageApi(exchange.request.path.pathWithinApplication().value())) return Mono.error(error)
        val proxy = exchange.getAttribute<Route>(GATEWAY_ROUTE_ATTR)?.id == "control-public"
        val transport = transportStatus(error, proxy)
        val code = transport ?: when (error) {
            is ErrorResponse -> error.statusCode.value()
            is DataBufferLimitException -> 413
            is TimeoutException, is NettyTimeout -> 504
            is WebClientRequestException -> 502
            else -> 500
        }
        val id = exchange.request.headers.getFirst("X-Request-Id").orEmpty()
        if (paymentCallbackPath(exchange.request.uri.rawPath)) {
            response.statusCode = HttpStatusCode.valueOf(code)
            response.headers.contentType = MediaType.TEXT_PLAIN
            return response.writeWith(Mono.just(response.bufferFactory().wrap("fail".toByteArray())))
        }
        val detail = if (transport == null) (error as? ResponseStatusException)?.reason else null
        if (code == 500) log.error("Gateway page request failed requestId={}", id, error)
        val scim = scimPath(exchange.request.uri.rawPath)
        val download = financialDownloadPath(exchange.request.method.name(), exchange.request.uri.rawPath)
        response.statusCode = HttpStatusCode.valueOf(if (scim || download) code else transport ?: 200)
        response.headers.contentType = if (scim) MediaType.parseMediaType(SCIM_MEDIA) else MediaType.APPLICATION_JSON
        val errorBody = if (scim) scimError(code, org.springframework.http.HttpStatus.resolve(code)?.reasonPhrase ?: "SCIM request failed")
            else PageResponse.failure(code, detail, id, UiLanguage.from(exchange.request.headers.getFirst(HttpHeaders.ACCEPT_LANGUAGE)))
        val body = mapper.writeValueAsBytes(errorBody)
        response.headers.contentLength = body.size.toLong()
        if (exchange.request.method == HttpMethod.HEAD) return response.setComplete()
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body)))
    }

    private fun transportStatus(error: Throwable, proxy: Boolean): Int? {
        if (error is GatewayAdmissionFailure) return if (error.failureCode == "control_timeout") 504 else 503
        if (!proxy) return null
        if (error is ResponseStatusException && error.statusCode.value() in setOf(502, 503, 504)) return error.statusCode.value()
        val causes = generateSequence(error) { it.cause }
        return when {
            causes.any { it is TimeoutException || it is NettyTimeout } -> 504
            causes.any { it is IOException || it is WebClientRequestException } -> 502
            else -> null
        }
    }
}
