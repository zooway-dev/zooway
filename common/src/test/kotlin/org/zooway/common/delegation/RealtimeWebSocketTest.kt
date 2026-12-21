package org.zooway.common.delegation

import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono

class RealtimeWebSocketTest {
    private fun newExchange(): ServerWebExchange {
        val type = ServerWebExchange::class.java
        val attributes = ConcurrentHashMap<String, Any>()
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
            check(method.name == "getAttributes")
            attributes
        } as ServerWebExchange
    }

    @Test
    fun `a timer firing before the wall clock deadline is visible during upstream cancellation`() {
        val exchange = newExchange()
        val seenAtCancel = AtomicReference<Boolean>()
        val relay = Mono.never<Void>().doOnCancel {
            seenAtCancel.set(RealtimeWebSocket.deadlineReached(exchange, Long.MAX_VALUE))
        }
        relay.timeout(RealtimeWebSocket.deadlineSignal(exchange, Duration.ZERO), Mono.empty())
            .block(Duration.ofSeconds(3))
        assertEquals(true, seenAtCancel.get())
        assertFalse(RealtimeWebSocket.deadlineReached(newExchange(), Long.MAX_VALUE))
    }

    @Test
    fun `closing early cancels the timer without marking a deadline`() {
        val exchange = newExchange()
        val timer = RealtimeWebSocket.deadlineSignal(exchange, Duration.ofMinutes(1))
        Mono.never<Void>().timeout(timer).subscribe().dispose()
        assertFalse(RealtimeWebSocket.deadlineReached(exchange, Long.MAX_VALUE))
        assertTrue(RealtimeWebSocket.deadlineReached(exchange, 0))
    }
}
