package org.zooway.protocol.diagnostics

import org.zooway.common.billing.BillingMode
import org.zooway.common.catalog.CatalogRefresh
import org.zooway.common.delegation.ProviderDiscoveryTarget
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.transport.ProviderHttpClients
import java.net.URI
import java.time.Duration
import java.util.concurrent.TimeoutException
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.ClientResponse
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

@Component
internal class ProviderDiscovery(private val registry: DiagnosticEndpointLookup, private val catalogs: CatalogRefresh,
                                 private val clients: ProviderHttpClients,
                                 private val mapper: ObjectMapper) {
    fun discover(target: ProviderDiscoveryTarget): Mono<ObjectNode> {
        val id = target.providerId
        if (registry.diagnosticTransport(id).manualModelDiscovery)
            return Mono.just(failure(id, "此云厂商使用专用模型目录，请从厂商控制台取得模型 ID 后批量导入。"))
        return Mono.defer {
            val cached = registry.cachedDiscovery(target)
            if (cached != null) Mono.just(cached)
            else catalogs.readSnapshot().map { registry.discovery(target, it) }
        }.flatMap { endpoint -> fetch(endpoint) }
            .timeout(Duration.ofSeconds(8))
            .onErrorResume(TimeoutException::class.java) { Mono.just(failure(id, "读取供应商模型目录超时，请检查连接并重试。")) }
            .onErrorResume { Mono.just(failure(id, "请核对供应商的 OpenAI Chat 基址、凭据和代理，并重试。")) }
    }

    private fun fetch(endpoint: UpstreamEndpoint): Mono<ObjectNode> {
        val url = URI.create(endpoint.baseUrl.toASCIIString().trimEnd('/') + "/models")
        return endpoint.authProvider.authorize(endpoint).flatMap { auth ->
            val headers = HttpHeaders()
            endpoint.upstreamHeaders.writeTo(headers)
            val privateValues = headers.headerSet().flatMap { it.value }.filterTo(mutableSetOf()) { it.isNotEmpty() }
            endpoint.staticKey()?.let(privateValues::add)
            auth.apply(headers, url, byteArrayOf())
            clients.clientFor(endpoint.proxy).get().uri(url).headers { it.putAll(headers) }.accept(MediaType.APPLICATION_JSON)
                .exchangeToMono { reply -> read(reply, endpoint.providerId, privateValues) }
        }.contextWrite { it.put(BillingMode::class.java, BillingMode.OFF) } // Listing models makes no billable inference.
    }

    private fun read(reply: ClientResponse, id: String, privateValues: Set<String>): Mono<ObjectNode> {
        val status = reply.statusCode().value()
        if (status !in 200..299) {
            // Cancel even an endless error body. Provider error text and response headers are private.
            return reply.bodyToFlux(DataBuffer::class.java).take(1).doOnNext { DataBufferUtils.release(it) }.then(
                Mono.just(failure(id, "上游未返回模型清单，请核对基址与凭据。", status)))
        }
        return DataBufferUtils.join(reply.bodyToFlux(DataBuffer::class.java), 2 * 1024 * 1024)
            .map { buffer ->
                try { ByteArray(buffer.readableByteCount()).also(buffer::read) } finally { DataBufferUtils.release(buffer) }
            }.defaultIfEmpty(byteArrayOf()).publishOn(Schedulers.parallel())
            .map { bytes ->
                val models = discoveryModels(mapper, mapper.readTree(bytes), privateValues)
                mapper.createObjectNode().put("providerId", id).put("ok", true).put("httpStatus", status).also { it.set("models", models) }
            }
            .onErrorResume(DataBufferLimitException::class.java) { Mono.just(failure(id, "上游模型清单超过 2 MiB 上限。", status)) }
            .onErrorResume { Mono.just(failure(id, "上游未返回有效的 OpenAI 模型清单。", status)) }
    }

    private fun failure(providerId: String, message: String, status: Int? = null): ObjectNode =
        mapper.createObjectNode().put("providerId", providerId).put("ok", false).put("message", message).also {
            status?.let { code -> it.put("httpStatus", code) }
            it.putArray("models")
        }
}

internal fun discoveryModels(mapper: ObjectMapper, root: JsonNode, privateValues: Set<String>): JsonNode {
    val data = root.path("data")
    require(data.isArray)
    val models = sortedMapOf<String, ObjectNode>()
    for (record in data) {
        val id = discoveryText(record.path("id"), privateValues) ?: continue
        if (id in models) continue
        val item = mapper.createObjectNode().put("id", id)
        discoveryText(record.path("owned_by"), privateValues)?.let { item.put("owned_by", it) }
        val created = record.path("created")
        if (created.isIntegralNumber && created.canConvertToLong() && created.longValue() >= 0 &&
            created.longValue().toString() !in privateValues) item.set("created", created)
        models[id] = item
    }
    return mapper.createArrayNode().addAll(models.values)
}

private fun discoveryText(value: JsonNode, privateValues: Set<String>): String? {
    if (!value.isString) return null
    val text = value.stringValue()
    return text.takeIf { it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl) && privateValues.none(it::contains) }
}
