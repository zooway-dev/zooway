package org.zooway.common.slots

import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class SlotAdmissionTest {
    private val g = SlotGrant(SlotPool("east","gateway"),17,42,UUID.randomUUID(),"writer",0,"pod",20000)
    @Test fun `writer deadline starts before network IO and late ACK cannot open admission`() {
        val gate = SlotAdmission()
        val sent = System.nanoTime()
        assertFalse(gate.ready())
        assertTrue(gate.renewed(g,sent,sent+2_000_000_000))
        assertFalse(gate.ready())
        gate.bound()
        assertTrue(gate.ready())
        assertFalse(gate.valid(sent+19_000_000_000))
        assertFalse(gate.renewed(g,sent+18_000_000_000,sent+19_000_000_001))
        gate.drain()
        assertFalse(gate.ready())
        assertThrows(org.springframework.web.server.ResponseStatusException::class.java,gate::requireReady)
    }
    @Test fun `an established supplier connection sends no new attempt after draining`() {
        val hits = java.util.concurrent.atomic.AtomicInteger()
        val server = reactor.netty.http.server.HttpServer.create().host("127.0.0.1").port(0)
            .handle { _,out -> hits.incrementAndGet(); out.sendString(reactor.core.publisher.Mono.just("ok")) }.bindNow()
        val gate = SlotAdmission()
        val pools = org.zooway.common.config.HttpClientPools(org.springframework.core.env.StandardEnvironment(),gate)
        try {
            assertTrue(gate.renewed(g,System.nanoTime()))
            gate.bound()
            fun request() = pools.provider.get().uri("http://127.0.0.1:${server.port()}/")
                .responseSingle { _,bytes -> bytes.asString() }.block(java.time.Duration.ofSeconds(3))
            assertEquals("ok",request())
            gate.drain()
            assertThrows(RuntimeException::class.java) { request() }
            assertThrows(org.zooway.common.delegation.RealtimeFrameError::class.java,org.zooway.common.delegation.RealtimeWebSocket.frameGuard(gate::ready))
            assertEquals(1,hits.get())
        } finally { pools.close(); server.disposeNow() }
    }

    @Test fun `legacy prepaid wire shape still decodes and round trips without slot fields`() {
        val mapper = tools.jackson.databind.json.JsonMapper.builder().build()
        val wire = """{"gatewayInstance":"old","returns":[]}"""
        val heart = mapper.readValue(wire,org.zooway.common.billing.PrepaidLease.Heartbeat::class.java)
        assertNull(heart.holderEpoch())
        assertEquals(mapper.readTree(wire),mapper.readTree(mapper.writeValueAsBytes(heart)))
        val grant = org.zooway.common.billing.PrepaidLease.Acquire(UUID.randomUUID(),null)
        val json = mapper.readTree(mapper.writeValueAsBytes(grant))
        assertFalse(json.has("holderEpoch"))
        assertFalse(json.has("slotFence"))
    }

    @Test fun `stable holder distinct from fenced epoch and credentials`() {
        val next = g.copy(epoch=43,boot=UUID.randomUUID(),podUid="new")
        assertEquals(g.holder(),next.holder())
        assertNotEquals(g.instance(),next.instance())
        assertEquals(g.epoch,SlotGrant.parse(g.instance(),g.fence())?.epoch)
        assertNull(SlotGrant.parse(g.instance(),null))
        assertNull(SlotGrant.parse("nfs.east.gateway.017.42",g.fence()))
    }
}
