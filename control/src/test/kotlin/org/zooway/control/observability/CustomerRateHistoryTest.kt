package org.zooway.control.observability

import org.zooway.common.i18n.UiLanguage
import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.PostgresFixture
import org.zooway.control.billing.ledger.openBillingRequest
import org.zooway.control.billing.ledger.writeLedgerHistory
import org.zooway.control.customerrate.retainKeyActivity
import org.zooway.control.http.ControlProblem
import org.zooway.control.maintenance.prepareLedgerWeek
import org.zooway.control.observability.traffic.CustomerRateHistoryQuery
import org.zooway.control.observability.traffic.model.CustomerRatePoint
import java.sql.Timestamp
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset.UTC
import java.util.TimeZone
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.PreparedStatementCreator
import org.springframework.jdbc.core.RowMapper

internal class CustomerRateHistoryTest {
    private class RecordedQueries(original: JdbcTemplate) : JdbcTemplate(original.dataSource!!) {
        val statements = mutableListOf<String>()

        override fun <T> query(psc: PreparedStatementCreator, rowMapper: RowMapper<T>): List<T> {
            dataSource!!.connection.use { connection ->
                psc.createPreparedStatement(connection).use { statements += it.toString().substringAfter(" wrapping ") }
            }
            return super.query(psc,rowMapper)
        }
    }

    @Test @ResourceLock(Resources.TIME_ZONE)
    fun `three retained local dates include the extra daylight saving hour`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val previous = TimeZone.getDefault()
            try {
                TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
                val team = UUID.randomUUID()
                pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'fall-back')",team)
                val key = pg.apiKey(team)
                val start = Instant.parse("2026-11-01T07:00:00Z")
                val end = Instant.parse("2026-11-04T07:59:50Z")
                val history = CustomerRateHistoryQuery(pg.db)
                assertEquals(start,history.forKey(key,start,end,end)["from"])
                val invalid = assertThrows(ControlProblem::class.java) { history.forKey(key,start.minusSeconds(10),end,end) }
                assertEquals("KEY_RATE_WINDOW_INVALID", invalid.body.properties?.get("code"))
                assertEquals("请按 America/Los_Angeles 时区选择今天和前两天内已结束的 10 秒时间窗", invalid.reason)
                val english = assertThrows(ControlProblem::class.java) {
                    UiLanguage.EN.inContext { history.forKey(key, start.minusSeconds(10), end, end) }
                }
                assertEquals("Use completed 10-second windows within today and the preceding two dates in America/Los_Angeles", english.reason)
            } finally {
                TimeZone.setDefault(previous)
            }
        }
    }

    @Test fun `late key metering and exact outstanding checks prune unrelated ledger weeks`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            pg.requestHistory()
            pg.partitions().customerRates(LocalDate.now())
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'rate-weeks')",team)
            val key = pg.apiKey(team)
            val last = Instant.now().epochSecond / 10
            val bucket = last - 12
            val at = Instant.ofEpochSecond(bucket * 10)
            val current = at.atZone(UTC).toLocalDate().with(DayOfWeek.MONDAY)
            val old = current.minusWeeks(2)
            val firstSeen = old.plusDays(1).atStartOfDay(UTC).toInstant()
            prepareLedgerWeek(pg.db,pg.tx,old)
            fun bill(id: String, accepted: Instant) = pg.tx.executeWithoutResult {
                val week = pg.db.openBillingRequest(id,firstSeen)
                pg.db.writeLedgerHistory("accepted_at","""UPDATE billing_request SET accepted_at=?,key_id=?,
                    outcome_fingerprint=sha256('finished'::bytea),last_update_time=statement_timestamp()
                    WHERE ledger_week=? AND request_id=?""",Timestamp.from(accepted),key,week,id)
                pg.db.update("""INSERT INTO billing_attempt(ledger_week,request_id,attempt_id,usage_status,purchase_status,cache_hit,cache_miss,output_tokens)
                    VALUES (?,?,'a','consistent','awaiting_price',1,5,9)""",week,id)
            }
            bill("late-window",at)
            bill("already-metered-live",firstSeen)
            bill("already-metered-archived",firstSeen)

            val traced = RecordedQueries(pg.db)
            val history = CustomerRateHistoryQuery(traced)
            assertTrue(bucket in history.exportWindows(bucket-1,last,last,Instant.now().plusSeconds(1)))
            pg.db.update("""INSERT INTO report_model_request(request_id,request_bucket,attempt_id,api,occurred_at,key_id,http_status)
                VALUES ('already-metered-live',?,'a','messages',?,?,200)""",bucket,Timestamp.from(at),key.toString())
            pg.db.update("INSERT INTO customer_rate_epoch(bucket,owners,archived_calls) VALUES (?,'{}',?::jsonb)",bucket,
                """{"$key":{"already-metered-archived":[2,0],"unbilled":[2,0]}}""")
            val point = history.points(bucket,bucket+1,key).single()
            assertEquals(3L,point.requests)
            assertEquals(15L,point.knownTokens.longValueExact())
            assertEquals(1L,point.pendingTokenItems)

            assertEquals(2,traced.statements.size)
            val allowed = setOf(current,old).map { it.toString().replace("-","") }
            for (sql in traced.statements) {
                val json = pg.db.queryForObject("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) $sql",String::class.java)!!
                val plan = pg.mapper.readTree(json).get(0)
                val leaves = mutableSetOf<String>()
                fun visit(node: tools.jackson.databind.JsonNode) {
                    val relation = node.path("Relation Name").asString("")
                    if (node.path("Actual Loops").asLong(0)>0 && (relation.startsWith("billing_request_w_") || relation.startsWith("billing_attempt_w_"))) leaves += relation
                    for (child in node.path("Plans")) visit(child)
                }
                visit(plan.path("Plan"))
                if (sql.startsWith("WITH")) assertTrue(leaves.any { it == "billing_request_w_" + old.toString().replace("-","") },json)
                else assertTrue(leaves.isEmpty(),json)
                assertTrue(leaves.all { it.substringAfter("_w_") in allowed },json)
                println("Key rate history ${if(sql.startsWith("WITH")) "points" else "export"}: ${plan.path("Execution Time")} ms; active ledger leaves=$leaves")
            }
        }
    }

    @Test fun `native tokens use provider totals and physical units stay outside the token count`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'native-rate')",team)
            val key = pg.apiKey(team)
            val bucket = Instant.now().epochSecond/10-2
            val at = Timestamp.from(Instant.ofEpochSecond(bucket*10))
            val week = at.toInstant().atZone(UTC).toLocalDate().with(java.time.DayOfWeek.MONDAY)
            fun fact(id: String, kind: String, api: String, usage: String, rank: Int = 2) {
                pg.db.update("INSERT INTO billing_request(ledger_week,request_id,accepted_at,first_seen_at,key_id) VALUES (?,?,?,?,?)",week,id,at,at,key)
                pg.db.update("""INSERT INTO billing_native_usage(endpoint_id,event_kind,item_id,request_id,attempt_id,
                    observed_at,billing_id,evidence_rank,payload) VALUES ('site',?,?,'origin','a',?,?,?,?::jsonb)""",kind,id,at,id,rank,
                    """{"api":"$api","usage":$usage}""")
            }
            fact("audio","realtime_response_usage","realtime","""{"input_tokens":8,"output_tokens":2,"input_token_details":{"cached_tokens":4}}""")
            fact("emb","inference_upstream_result","openai-embeddings","""{"reported":{"prompt_tokens":7},"calls":1}""")
            fact("tts","inference_upstream_result","openai-audio-speech","""{"input_characters":100}""")
            fact("video","media_upstream_result","ark-video","""{"completion_tokens":4,"duration":5}""")
            fact("image","media_upstream_result","openai-images","""{"images":3}""")
            fact("pending","realtime_response_usage","realtime","{}",1)
            fact("oversize","inference_upstream_result","openai-embeddings","""{"reported":{"total_tokens":9223372036854775808}}""")
            val point = CustomerRateHistoryQuery(pg.db).points(bucket,bucket+1,key).single()
            assertEquals(21L,point.knownTokens.longValueExact())
            assertEquals(2L,point.pendingTokenItems)
            assertEquals(0L,point.requests)
        }
    }

    @Test fun `late receipts change the original ten seconds and all key IDs appear in the scrape`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'rate-observation')",team)
            val key = pg.apiKey(team)
            val idle = pg.apiKey(team)
            pg.db.update("UPDATE account_api_key SET deleted=true,last_update_time=now() WHERE id=?",idle)
            pg.requestHistory()
            pg.partitions().customerRates(java.time.LocalDate.now())
            val history = CustomerRateHistoryQuery(pg.db)
            val end = Instant.now().epochSecond/10
            val window = end-3
            val start = Instant.ofEpochSecond(window*10)
            val request = GatewayRequestId.create(start)
            val stamp = Timestamp.from(start)
            val week = start.atZone(UTC).toLocalDate().with(java.time.DayOfWeek.MONDAY)
            pg.db.update("""INSERT INTO customer_rate_epoch(bucket,owners,quotas) VALUES (?,'{}',?::jsonb)""",window,
                """{"grants":{"key/$key":{"rpm":2,"tpm":500}}}""")
            pg.db.update("""INSERT INTO report_model_request(request_id,request_bucket,attempt_id,api,occurred_at,key_id,http_status)
                VALUES (?,?,'first','messages',?, ?,200),(?,?,'other','messages',?,?,429)""",
                request,window,stamp,key.toString(),GatewayRequestId.create(start),window,stamp,key.toString())
            val at = Instant.ofEpochSecond(end*10)
            fun value() = history.points(window,window+1,key).single()
            assertEquals(1,value().pendingTokenItems)
            // A receipt that arrives after a manual daily cleanup can exist in both the reopened
            // summary leaf and the archived Key bucket. Each original request still counts once.
            val child = pg.db.queryForObject("SELECT tableoid::regclass::text FROM report_model_request WHERE request_id=?",
                String::class.java, request)!!
            pg.tx.executeWithoutResult { retainKeyActivity(pg.db, child, window) }
            assertEquals(2L, value().requests)
            assertEquals(1L, value().responses429)
            assertEquals(1L, value().pendingTokenItems)
            pg.db.update("INSERT INTO billing_request(ledger_week,request_id,first_seen_at,accepted_at,key_id) VALUES (?,?,?,?,?)",week,request,stamp,stamp,key)
            pg.db.update("""UPDATE billing_request SET outcome_fingerprint=sha256('test delivery'::bytea) WHERE request_id=?""",request)
            assertEquals(1,value().pendingTokenItems)
            pg.db.update("""INSERT INTO billing_attempt(ledger_week,request_id,attempt_id,usage_status,purchase_status,cache_hit,cache_miss,cache_write,output_tokens)
                VALUES (?,?,'first','consistent','awaiting_price',4,6,3,5)""",week,request)
            val row = value()
            assertEquals(2L,row.requests)
            assertEquals(1L,row.responses429)
            assertEquals(0L,row.pendingTokenItems)
            assertEquals(15L,row.knownTokens.longValueExact())
            assertEquals(500L,row.allocatedTokens.longValueExact())
            pg.db.update("""UPDATE billing_request SET outcome_fact='{"attemptCount":2,"dispatched":true}',last_update_time=now()
                WHERE request_id=?""",request)
            assertEquals(15L,value().knownTokens.longValueExact())
            assertEquals(1L,value().pendingTokenItems)
            pg.db.update("""INSERT INTO billing_attempt(ledger_week,request_id,attempt_id,usage_status,purchase_status,cache_hit,cache_miss,output_tokens)
                VALUES (?,?,'second','consistent','awaiting_price',0,0,0)""",week,request)
            assertEquals(0L,value().pendingTokenItems)
            assertEquals(listOf(row).map { it.keyId },(history.forKey(key,start,start.plusSeconds(10),at)["points"] as List<*>)
                .map { (it as CustomerRatePoint).keyId })
            val scrape = history.prometheus(at)
            assertTrue("zooway_customer_rate_known_tokens_last_minute{key_id=\"$key\"} 15\n" in scrape)
            assertTrue("zooway_customer_rate_requests_last_minute{key_id=\"$idle\"} 0\n" in scrape)
            assertTrue("zooway_customer_rate_requests_last_10_seconds{key_id=\"$key\"} 0\n" in scrape)
            assertTrue("zooway_customer_rate_requests_last_10_seconds{key_id=\"$idle\"} 0\n" in scrape)
            val next = end+2
            assertTrue(window in history.exportWindows(history.oldest(at),end+1,next))
            assertFalse(pg.mapper.writeValueAsString(row).contains("readVersion"))
        }
    }
}
