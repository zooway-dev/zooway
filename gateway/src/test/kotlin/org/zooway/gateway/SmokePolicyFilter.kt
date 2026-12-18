package org.zooway.gateway

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.cloud.gateway.filter.GlobalFilter
import org.springframework.cloud.gateway.filter.factory.rewrite.ModifyRequestBodyGatewayFilterFactory
import org.springframework.core.Ordered
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import tools.jackson.databind.node.ObjectNode

/** A configured policy after model selection must run in either Protocol deployment mode. */
@Component
@ConditionalOnProperty("smoke.policy.enabled", havingValue = "true")
class SmokePolicyFilter(factory: ModifyRequestBodyGatewayFilterFactory) : GlobalFilter, Ordered {
    private val policy = factory.apply(ModifyRequestBodyGatewayFilterFactory.Config().setRewriteFunction(
        ObjectNode::class.java, ObjectNode::class.java,
    ) { _, body -> Mono.just(requireNotNull(body).apply { putObject("metadata").put("user_id", "smoke-policy") }) })

    override fun getOrder() = 0

    override fun filter(exchange: ServerWebExchange, chain: GatewayFilterChain): Mono<Void> {
        exchange.response.beforeCommit {
            Mono.fromRunnable { exchange.response.headers.set("X-Smoke-Policy", "applied") }
        }
        val request = exchange.request.mutate()
            .headers { it.set("anthropic-beta", "smoke-policy") }.build()
        val filtered = exchange.mutate().request(request).build()
        return if (request.path.value().endsWith("/messages")) policy.filter(filtered, chain) else chain.filter(filtered)
    }
}
