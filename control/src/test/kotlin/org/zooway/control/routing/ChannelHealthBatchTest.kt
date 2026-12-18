package org.zooway.control.routing

import org.zooway.common.routing.ChannelRouting.Cause
import org.zooway.common.routing.ChannelRouting.Claim
import org.zooway.common.routing.ChannelRouting.Fault
import org.zooway.control.PostgresFixture
import org.zooway.control.alerts.AlertRepo
import org.zooway.control.config.ChannelHealthSettings
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

internal class ChannelHealthBatchTest {
    @Test fun `mixed scope reports keep distinct samples and competing Controls grant one probe for both scopes`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val nodes = List(2) {
                val policy = ChannelHealthSettings()
                ChannelHealthService(ChannelHealthManager(ChannelHealthRepo(pg.db), AlertRepo(pg.db), policy),
                    ChannelHealthQuery(pg.db, policy))
            }
            val endpoint = "ds-flash"
            val target = nodes.first().view().targets().getValue(endpoint)
            fun fault(scope: String, cause: Cause) = Fault(scope,0,cause,UUID.randomUUID(),System.currentTimeMillis(),0,null)
            val sample = fault(target.endpointScope(),Cause.SERVER)
            val billing = fault(target.credentialScope(),Cause.BILLING)
            pg.tx.executeWithoutResult { nodes.first().report(listOf(sample,billing,sample)) }
            val initial = nodes.first().view().states()
            assertEquals("BILLING",initial.getValue(target.credentialScope()).reason())
            assertEquals(0L,initial.getValue(target.endpointScope()).untilMs())
            pg.tx.executeWithoutResult { nodes.last().report(listOf(sample,fault(target.endpointScope(),Cause.SERVER),
                billing,fault(target.endpointScope(),Cause.SERVER))) }
            assertEquals("SERVER",nodes.last().view().states().getValue(target.endpointScope()).reason())
            pg.db.update("""UPDATE routing_channel_health SET cooldown_until=now()-INTERVAL '1 second'
                WHERE scope=ANY(?::text[])""",target.scopes().toTypedArray())
            val gate = CyclicBarrier(2)
            fun claim(node: ChannelHealthService): UUID? {
                val token = UUID.randomUUID()
                gate.await(5,TimeUnit.SECONDS)
                return pg.tx.execute { token.takeIf { node.claim(Claim(endpoint,token,120000)).granted() } }
            }
            val winner = Executors.newFixedThreadPool(2).use { executor ->
                val claims = nodes.map { node -> executor.submit<UUID?> { claim(node) } }
                claims.mapNotNull { it.get(10,TimeUnit.SECONDS) }.single()
            }
            assertEquals(2,pg.db.queryForObject("SELECT count(*) FROM routing_channel_health WHERE probe_token=?",Int::class.java,winner))
            pg.tx.executeWithoutResult { nodes.first().report(listOf(sample,billing)) }
            repeat(2) { pg.tx.executeWithoutResult { finishChannelProbe(pg.db,winner) } }
            assertEquals(listOf(1L,1L),target.scopes().map { nodes.first().view().states().getValue(it).epoch() })
        }
    }
}
