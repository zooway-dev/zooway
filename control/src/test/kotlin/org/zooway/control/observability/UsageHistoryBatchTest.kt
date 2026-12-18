package org.zooway.control.observability

import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.PostgresFixture
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

internal class UsageHistoryBatchTest {
    @Test fun `concurrent summary and usage batches agree on finished ownership actual TPM and conflicting replay`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'metered')",team)
            val key = pg.apiKey(team)
            val history = pg.requestHistory()
            val at = Instant.now()
            val ids = (1..32).map { GatewayRequestId.create(at) }
            val seed = pg.mapper.createObjectNode().put("timestamp",at.toString()).put("api","chat/completions")
                .put("attemptId","a").put("keyId",key.toString()).put("teamId",team.toString())
            val summaries = ids.map { seed.deepCopy().put("requestId",it).put("event","gateway_request_finished")
                .put("service","gateway").put("attemptCount",1).put("deliveredAttemptId","a").put("httpStatus",200) }
            val meters = ids.map { seed.deepCopy().put("requestId",it).put("event","attempt_finished").put("service","protocol")
                .also { it.putObject("reconciliation").put("status","consistent").put("inputTokens",10).put("cacheHitTokens",4)
                    .put("cacheMissTokens",6).put("outputTokens",2).put("totalTokens",12) } }
            pg.db.batchUpdate("INSERT INTO customer_rate_token_window(request_id,key_id,estimated) VALUES (?,?,?)",
                ids.take(16).map { arrayOf<Any>(it,key,30) })
            val usage = history.writer(pg.mapper)
            val start = CyclicBarrier(2)
            Executors.newFixedThreadPool(2).use { threads ->
                val gateway = threads.submit { start.await(); pg.tx.executeWithoutResult { usage.storeUsage(summaries,summaries) } }
                val protocol = threads.submit { start.await(); pg.tx.executeWithoutResult { usage.storeUsage(meters.reversed()) } }
                listOf(gateway,protocol).forEach { it.get(20,TimeUnit.SECONDS) }
            }
            pg.tx.executeWithoutResult { usage.storeUsage(meters + summaries,summaries) }
            assertEquals(32,pg.db.queryForObject("""SELECT count(*) FROM report_model_request WHERE finished
                AND usage_tokens=12 AND key_id=? AND team_id=?""",Int::class.java,key.toString(),team.toString()))
            assertEquals(16,pg.db.queryForObject("SELECT count(*) FROM customer_rate_token_window WHERE actual=12",Int::class.java))
            val changed = meters.first().deepCopy()
            changed.withObjectProperty("reconciliation").put("outputTokens",3).put("totalTokens",13)
            pg.tx.executeWithoutResult { usage.storeUsage(listOf(changed)) }
            assertEquals(-1L,pg.db.queryForObject("SELECT actual FROM customer_rate_token_window WHERE request_id=?",Long::class.java,ids.first()))
            assertEquals(31,pg.db.queryForObject("SELECT count(*) FROM report_model_request WHERE usage_tokens=12",Int::class.java))
        }
    }
}
