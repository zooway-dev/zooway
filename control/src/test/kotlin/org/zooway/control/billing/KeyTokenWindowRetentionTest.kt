package org.zooway.control.billing

import org.zooway.common.billing.RealtimeFunding
import org.zooway.common.billing.WalletReservation
import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.PostgresFixture
import org.zooway.control.billing.ledger.recordRateTokens
import org.zooway.control.billing.ledger.recordRealtimeRateRounds
import org.zooway.control.config.DeploymentTime
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException

internal class KeyTokenWindowRetentionTest {
    @Test fun `overlapping metered realtime callbacks across midnight create one row per round`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val midnight = LocalDate.now(DeploymentTime.zone).atStartOfDay(DeploymentTime.zone).toInstant()
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'realtime')", team)
            val key = pg.apiKey(team)
            val attempt = UUID.randomUUID().toString()
            fun record(seconds: Long, rounds: IntRange, owner: UUID = key) = pg.tx.executeWithoutResult {
                val session = RealtimeFunding(team, owner, "session", attempt,
                    "qwen-audio-3.1-realtime-plus", "endpoint", midnight.plusSeconds(seconds))
                pg.db.recordRealtimeRateRounds(session, rounds)
            }
            val start = CyclicBarrier(2)
            Executors.newFixedThreadPool(2).use { workers ->
                listOf(-1L to 1..3, 1L to 2..4).map { (time, rounds) -> workers.submit {
                    start.await(10, TimeUnit.SECONDS)
                    record(time, rounds)
                } }.forEach { it.get(10, TimeUnit.SECONDS) }
            }
            record(1, 1..4)
            val anotherKey = pg.apiKey(team)
            assertThrows(ResponseStatusException::class.java) {
                record(1, 4..5, anotherKey)
            }
            assertEquals(4, pg.db.queryForObject("SELECT count(*) FROM customer_rate_token_window", Int::class.java))
            assertEquals(listOf(1, 1, 1, 1), pg.db.queryForList(
                "SELECT count(*)::int FROM customer_rate_token_window WHERE key_id=? GROUP BY request_id", Int::class.java, key))
        }
    }

    @Test fun `midnight replay uses the original grant for dated and undated identities`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val midnight = LocalDate.now(DeploymentTime.zone).atStartOfDay(DeploymentTime.zone).toInstant()
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'rate')",team)
            val key = pg.apiKey(team)
            val original = midnight.minusSeconds(1)
            val dated = GatewayRequestId.create(original)
            val turn = "rt-${UUID.randomUUID()}-2"
            fun reserve(id: String, seconds: Long, estimate: Long = 10) = pg.tx.executeWithoutResult {
                val request = WalletReservation.Request(team,id,"model","test",listOf("e"),midnight.plusSeconds(seconds),"pod",key)
                pg.db.recordRateTokens(key,request.withRateEstimate(estimate))
            }
            reserve(dated,-1)
            reserve(dated,1)
            val start = CyclicBarrier(2)
            Executors.newFixedThreadPool(2).use { workers ->
                listOf(-1L,1L).map { seconds -> workers.submit {
                    start.await(10,TimeUnit.SECONDS)
                    reserve(turn,seconds)
                } }.forEach { it.get(10,TimeUnit.SECONDS) }
            }
            assertEquals(2,pg.db.queryForObject("SELECT count(*) FROM customer_rate_token_window",Int::class.java))
            assertThrows(ResponseStatusException::class.java) { reserve(turn,1,20) }
            assertEquals(original.atZone(DeploymentTime.zone).toLocalDate(),pg.db.queryForObject(
                "SELECT admission_day FROM customer_rate_token_window WHERE request_id=?",LocalDate::class.java,dated))
            val child = pg.db.queryForObject("SELECT tableoid::regclass::text FROM customer_rate_token_window WHERE request_id=?",String::class.java,dated)
            pg.partitions().accounts(midnight.plusSeconds(3*86400))
            assertNull(pg.db.queryForObject("SELECT to_regclass(?)::text",String::class.java,child))
        }
    }
}
