package org.zooway.common.slots

import java.util.concurrent.TimeUnit
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.core.Ordered
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono

/** Only slot-mode contexts install this filter. One renewal worker updates the clock; admission is a volatile read. */
@ConditionalOnProperty(name=["zooway.storage-mode"],havingValue="nfs-slot")
class SlotAdmission : WebFilter, Ordered {
    @Volatile var writer: SlotGrant? = null
        private set
    @Volatile private var deadline = 0L
    @Volatile private var bound = false
    @Volatile private var draining = false
    fun valid(now: Long = System.nanoTime()) = writer != null && deadline-now > 0
    fun ready() = bound && !draining && valid()
    fun renewed(g: SlotGrant, sent: Long, now: Long = System.nanoTime()): Boolean {
        val margin = minOf(1000L,maxOf(1L,g.ttlMs/5))
        val until = sent+TimeUnit.MILLISECONDS.toNanos(g.ttlMs-margin)
        if (until-now <= 0 || writer != null && !valid(now)) return false
        deadline = until
        writer = g
        return true
    }
    fun bound() { bound = true }
    fun drain() { draining = true }
    fun requireReady() { if (!ready()) throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Slot lease unavailable") }
    override fun getOrder() = Ordered.HIGHEST_PRECEDENCE
    override fun filter(exchange: ServerWebExchange, chain: WebFilterChain): Mono<Void> {
        val path = exchange.request.path.pathWithinApplication().value()
        if (ready() || path == "/readyz" || path == "/livez" || path == "/internal/metrics") return chain.filter(exchange)
        exchange.response.statusCode = HttpStatus.SERVICE_UNAVAILABLE
        return exchange.response.setComplete()
    }
}

class SlotBound(val grant: SlotGrant)
class SlotDrained(val grant: SlotGrant)
