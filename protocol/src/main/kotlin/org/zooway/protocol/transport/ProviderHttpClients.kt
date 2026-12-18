package org.zooway.protocol.transport

import org.zooway.common.billing.BillingMode
import org.zooway.common.billing.mq.BillingMqNode
import org.zooway.common.config.HttpClientPools
import org.zooway.protocol.config.ProtocolBodySettings
import io.netty.handler.codec.http.HttpHeaderNames
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.client.reactive.ReactorClientHttpConnector
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Mono

private const val ADMITTED_CHAT = "org.zooway.protocol.admittedChat"

@Component
internal class ProviderHttpClients(
    pools: HttpClientPools, builder: WebClient.Builder,
    bodySettings: ProtocolBodySettings, private val requireBillingReady: (() -> Unit)?
) {
    @Autowired constructor(pools: HttpClientPools, builder: WebClient.Builder, bodySettings: ProtocolBodySettings,
                           mq: BillingMqNode? = null) : this(pools, builder, bodySettings, mq?.let { it::requireReady })

    private val buildClient: (UpstreamProxy) -> WebClient
    @Volatile private var clients: Map<UpstreamProxy, WebClient> = emptyMap()

    init {
        val maxBytes = bodySettings.maxNonStreamResponseSize.toBytes()
        require(maxBytes in 1L..Int.MAX_VALUE.toLong()) {
            "protocol.max-non-stream-response-size must be between 1 and ${Int.MAX_VALUE} bytes"
        }
        val httpClient = pools.provider.compress(true)
            .metrics(true) { _: String -> "/provider" }
            // Netty supplies its User-Agent before WebClient applies the endpoint's headers.
            .doOnRequest { request, _ -> request.requestHeaders().remove(HttpHeaderNames.USER_AGENT) }
        val configured = builder.clone().codecs { it.defaultCodecs().maxInMemorySize(maxBytes.toInt()) }
        if (requireBillingReady != null) configured.filter { request, next ->
            if (request.attributes()[ADMITTED_CHAT] == true) next.exchange(request)
            else Mono.deferContextual { context ->
                if (context.getOrDefault(BillingMode::class.java, BillingMode.current) == BillingMode.FULL) requireBillingReady()
                next.exchange(request)
            }
        }
        buildClient = { proxy ->
            configured.clone().clientConnector(ReactorClientHttpConnector(proxy.configure(httpClient))).build()
        }
    }

    fun prepare(proxies: Set<UpstreamProxy>): () -> Unit {
        val previous = clients
        val current = proxies.associateWith { previous[it] ?: buildClient(it) }
        return { clients = current }
    }

    // The permit belongs to this POST. A later health change applies to the next attempt.
    fun chatPost(proxy: UpstreamProxy, mode: BillingMode): WebClient.RequestBodyUriSpec {
        val post = clientFor(proxy).post()
        if (requireBillingReady != null) {
            if (mode == BillingMode.FULL) requireBillingReady()
            post.attribute(ADMITTED_CHAT, true)
        }
        return post
    }

    // An already selected endpoint may finish its POST after a proxy refresh.
    fun clientFor(proxy: UpstreamProxy): WebClient = clients[proxy] ?: buildClient(proxy)
}
