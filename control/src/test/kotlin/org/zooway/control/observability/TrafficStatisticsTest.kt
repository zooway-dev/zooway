package org.zooway.control.observability

import org.zooway.control.PostgresFixture
import org.zooway.control.billing.reports.CostAnalyticsQuery
import org.zooway.control.billing.reports.CostSelection
import org.zooway.control.config.DeploymentTime
import org.zooway.control.http.ControlProblem
import org.zooway.control.http.HistoryWindow
import org.zooway.control.observability.analytics.ObservedTraffic
import org.zooway.control.observability.fixture.traceService
import org.zooway.control.observability.traffic.TrafficQuery
import org.zooway.control.observability.traffic.TrafficStatisticsService
import org.zooway.control.reporting.operatingAmounts
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode

internal class TrafficStatisticsTest {
    @Test fun absoluteCrossMidnightWindowIncludesPartialBucketAndChecksOwnership() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'team')", team)
            val mine = pg.apiKey(team)
            val other = pg.apiKey(team)
            val user = pg.db.queryForObject("SELECT user_id FROM account_api_key WHERE id=?", UUID::class.java, mine)!!
            val midnight = Instant.now().truncatedTo(ChronoUnit.DAYS)
            val from = midnight.minusSeconds(30)
            val to = midnight.plusSeconds(30).plusMillis(250)
            fun event(id: String, at: Instant, key: UUID = mine) = pg.mapper.createObjectNode()
                .put("service","gateway").put("event","gateway_request_finished").put("api","chat/completions")
                .put("timestamp",at.toString()).put("requestId",id).put("attemptId",id).put("httpStatus",200)
                .put("teamId",team.toString()).put("keyId",key.toString()).put("publicModel","trial")
            pg.requestHistory().store(listOf(event("before",from.minusMillis(1)),event("start",from),
                event("peer",midnight,other),event("partial",to.minusMillis(1)),event("end",to)))
            val window = HistoryWindow.observation(from, to)
            val stats = TrafficStatisticsService(TrafficQuery(pg.db))
            fun series(owner: UUID?, expected: Long): List<*> {
                val result = stats.overview("24h", mapOf("teamId" to team.toString()), owner, absolute = window)
                assertEquals(from, result["from"])
                assertEquals(to, result["to"])
                assertEquals(expected, (result["summary"] as Map<*,*>)["totalRequests"])
                return (result["timeSeries"] as List<*>).map { (it as Map<*,*>)["total"] }
            }
            assertEquals(listOf(2L, 1L),series(null, 3L))
            assertEquals(listOf(1L, 1L),series(user, 2L))
        }
    }

    @Test fun optionalTrafficBoundsUseTheObservationDayLimit() {
        assertNull(HistoryWindow.observation(null, null))
        val from = Instant.parse("2026-01-01T01:00:00Z")
        val last = from.atZone(DeploymentTime.zone).plusDays(31).toInstant()
        assertEquals(last,HistoryWindow.observation(from,last)?.to)
        assertThrows(ControlProblem::class.java) { HistoryWindow.observation(null,last) }
        assertThrows(ControlProblem::class.java) { HistoryWindow.observation(from,null) }
        assertThrows(ControlProblem::class.java) { HistoryWindow.observation(last,from) }
        assertThrows(ControlProblem::class.java) { HistoryWindow.observation(from,last.plusNanos(1)) }
    }

    @Test fun `replayed attempts internal HTTP and foreign keys cannot inflate the selected request scope`() {
        PostgresFixture.open().use { pg ->
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'team')", team)
            val mine = pg.apiKey(team)
            val other = pg.apiKey(team)
            val user = pg.db.queryForObject("SELECT user_id FROM account_api_key WHERE id=?", UUID::class.java, mine)!!
            val end = Instant.now().truncatedTo(ChronoUnit.MILLIS)
            val traces = traceService(pg.db, pg.mapper)
            pg.partitions().traces(java.time.LocalDate.now())
            fun event(id: String, attempt: String, name: String, key: UUID, api: String = "chat/completions") =
                pg.mapper.createObjectNode().put("service","gateway").put("event",name).put("api",api)
                    .put("timestamp",end.minusSeconds(10).toString()).put("requestId",id).put("attemptId",attempt)
                    .put("teamId",team.toString()).put("keyId",key.toString()).put("httpStatus",200).put("durationMs",60)
            val finish = "gateway_request_finished"
            val route = "gateway_route_selected"
            val rows = listOf(event("r1","one",route,mine).put("endpointId","A"),
                event("r1","two",route,mine).put("endpointId","B"), event("r1","two",finish,mine),
                event("r2","one",finish,other).put("httpStatus",503), event("ops","one",finish,mine,"unmatched"),
                event("limit","one",finish,mine).put("timestamp",end.toString()),
                event("cancel","one",finish,mine).putNull("httpStatus").putNull("durationMs"),
                event("zero","one",finish,mine).put("durationMs",0).put("timestamp",end.minusSeconds(3600).toString()))
            traces.store(rows)
            traces.store(rows)
            val requests = pg.requestHistory()
            requests.store(rows)
            requests.store(rows)
            assertEquals(listOf("-1|-1", "200|0"), pg.db.queryForList("""SELECT http_status||'|'||duration_ms
                FROM report_model_request WHERE request_id IN ('cancel','zero') ORDER BY request_id""", String::class.java))
            val fast = requests.page(1,10,end.minusSeconds(7200),end,mapOf("durationMax" to "0", "outcome" to "ok")).items
            assertEquals(listOf("zero"), fast.map { it["requestId"] })
            assertEquals(0L, fast.single()["durationMs"])
            val cancelled = requests.page(1,10,end.minusSeconds(7200),end, emptyMap()).items.single { it["requestId"] == "cancel" }
            assertEquals(-1L, cancelled["durationMs"])
            assertEquals(-1, cancelled["httpStatus"])
            val stats = TrafficStatisticsService(TrafficQuery(pg.db))
            val firstDiagnosis = stats.overview("15m", emptyMap(), to=end)["diagnosis"] as Map<*,*>
            assertEquals("single_observation", firstDiagnosis["scope"])
            fun summary(filters: Map<String,String>, owner: UUID? = null, keys: List<UUID> = emptyList()) =
                stats.overview("15m",filters,owner,keys,end)["summary"] as Map<*,*>
            assertEquals(3L, summary(emptyMap())["totalRequests"])
            assertEquals(0.5, summary(emptyMap())["successRate"])
            assertEquals(1L, summary(emptyMap())["unknownStatus"])
            assertEquals(0L, summary(mapOf("endpointId" to "A"))["totalRequests"])
            assertEquals(1L, summary(mapOf("endpointId" to "B"))["totalRequests"])
            val scope = mapOf("teamId" to team.toString())
            assertEquals(2L, summary(scope,user,listOf(mine,other))["totalRequests"])
            assertEquals(0L, summary(scope,user,listOf(other))["totalRequests"])
            pg.db.update("UPDATE account_api_key SET deleted=true WHERE id=?", mine)
            assertEquals(-1.0, summary(scope,user)["successRate"])
        }
    }

    @Test fun `model and key drilldowns use the final attempt and retain missing measurements`() {
        PostgresFixture.open().use { pg ->
            val now = Instant.now().truncatedTo(ChronoUnit.MILLIS)
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'team')", team)
            val mine = pg.apiKey(team)
            val other = pg.apiKey(team)
            val user = pg.db.queryForObject("SELECT user_id FROM account_api_key WHERE id=?", UUID::class.java, mine)!!
            fun event(id: String, attempt: String, kind: String, service: String = "gateway") =
                pg.mapper.createObjectNode().put("event", kind).put("service", service).put("requestId", id)
                    .put("attemptId", attempt).put("timestamp", now.minusSeconds(1).toString()).put("api", "messages")
            fun finish(id: String, key: UUID, duration: Long, status: Int) = event(id, "last", "gateway_request_finished")
                .put("keyId", key.toString()).put("teamId", team.toString()).put("httpStatus", status).put("durationMs", duration)
            fun route(id: String, attempt: String, endpoint: String) = event(id, attempt, "gateway_route_selected")
                .put("publicModel", "model").put("endpointId", endpoint)
            fun measured(attempt: String, total: Long, ttft: Long) = event("retry", attempt, "upstream_attempt_finished", "protocol")
                .put("ttftMs", ttft).put("streaming", true).put("providerId", "provider").put("usageFinal", true).also {
                    it.putObject("reconciliation").put("status","consistent").put("totalTokens",total)
                        .put("inputTokens",10).put("cacheHitTokens",6).put("cacheMissTokens",4).put("cacheWriteTokens",2)
                        .put("outputTokens",total - 10)
                }
            val rows = listOf(route("retry","first","A"), measured("first",900,1500),
                route("retry","last","B"), measured("last",15,216), finish("retry",mine,1200,200),
                route("unknown","last","B"), finish("unknown",mine,1800,502),
                route("foreign","last","A"), finish("foreign",other,9000,503))
            val traces = traceService(pg.db, pg.mapper)
            val requests = pg.requestHistory()
            pg.partitions().traces(java.time.LocalDate.now())
            repeat(2) { traces.store(rows); requests.store(rows) }
            val stats = TrafficStatisticsService(TrafficQuery(pg.db))
            fun report(filters: Map<String,String>, owner: UUID? = null, keys: List<UUID> = emptyList()): JsonNode =
                pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(stats.overview("15m",filters,owner,keys,now))
            val tenant = report(mapOf("teamId" to team.toString()),user,listOf(mine,other))
            val summary = tenant.path("summary")
            assertEquals(15, summary.path("totalTokens").asInt())
            assertEquals(0.6, summary.path("cacheHitRate").asDouble())
            assertEquals(1, summary.path("unknownUsageRequests").asInt())
            val model = tenant.path("byModel").single()
            assertEquals("model", model.path("publicModel").asString())
            assertEquals(2, model.path("requests").asInt())
            assertEquals(216, model.path("ttftMs").asInt())
            assertEquals(mine.toString(), tenant.path("byKey").single().path("id").asString())
            assertEquals(0.000015, tenant.path("modelTokenSeries").single().path("values").last().asDouble())
            assertEquals(-1, tenant.path("modelTtftSeries").single().path("values").first().intValue())
            assertEquals(1, tenant.path("non200ByModelSeries").single().path("values").last().asInt())
            val slow = tenant.path("slowRequests")
            assertEquals(listOf("unknown","retry"),slow.toList().map { it.path("requestId").asString() })
            assertEquals(-1, slow.first().path("ttftMs").intValue())
            assertFalse(slow.first().has("endpointId"))
            assertFalse(tenant.has("byEndpoint"))
            assertFalse(tenant.has("diagnosis"))
            val admin = report(emptyMap())
            val endpoints = admin.path("byEndpoint").associateBy { it.path("id").asString() }
            assertEquals(1, endpoints.getValue("A").path("requests").asInt())
            assertEquals(1, endpoints.getValue("A").path("failoverOut").asInt())
            assertEquals(2, endpoints.getValue("B").path("requests").asInt())
            val diagnosis = report(mapOf("endpointId" to "B")).path("diagnosis")
            assertEquals("single_team", diagnosis.path("scope").asString())
            assertEquals(1, diagnosis.path("affectedTeams").asInt())
            assertEquals(2, diagnosis.path("affectedEndpoints").asInt())
            assertEquals(3, diagnosis.path("platform").path("requests").asInt())
            assertEquals(2, diagnosis.path("selected").path("requests").asInt())
            assertEquals(0.5, diagnosis.path("selected").path("successRate").asDouble())
            val noSamples = report(mapOf("businessId" to "absent")).path("diagnosis")
            assertEquals("insufficient_data", noSamples.path("scope").asString())
            assertEquals(-1.0, noSamples.path("selected").path("successRate").doubleValue())
            assertEquals(-1, report(mapOf("endpointId" to "A")).path("summary").path("totalTokens").intValue())
            pg.db.update("INSERT INTO billing_request(request_id,first_seen_at) VALUES ('retry',now())")
            pg.db.update("""INSERT INTO billing_attempt(request_id,attempt_id,usage_status,purchase_status)
                VALUES ('retry','last','conflicting_records','conflicting_records')""")
            val disputed = report(mapOf("endpointId" to "B")).path("summary")
            assertEquals(-1, disputed.path("totalTokens").intValue())
            assertEquals(216, disputed.path("avgTtftMs").asInt())
        }
    }

    @Test fun `diagnosis distinguishes one failing channel across teams from failures on multiple channels`() {
        PostgresFixture.open().use { pg ->
            val end = Instant.now().truncatedTo(ChronoUnit.MILLIS)
            val traces = traceService(pg.db, pg.mapper)
            val requests = pg.requestHistory()
            pg.partitions().traces(java.time.LocalDate.now())
            val first = UUID.randomUUID().toString()
            val second = UUID.randomUUID().toString()
            fun observe(id: String, team: String, endpoint: String, status: Int) {
                val base = pg.mapper.createObjectNode().put("requestId",id).put("attemptId","last").put("service","gateway")
                    .put("teamId",team).put("timestamp",end.minusSeconds(5).toString()).put("api","messages")
                val rows = listOf(base.deepCopy().put("event","gateway_route_selected").put("endpointId",endpoint),
                    base.deepCopy().put("event","gateway_request_finished").put("httpStatus",status))
                traces.store(rows)
                requests.store(rows)
            }
            fun diagnosis() = TrafficStatisticsService(TrafficQuery(pg.db)).overview("15m", mapOf("teamId" to first), to=end)["diagnosis"] as Map<*,*>
            observe("down-one", first, "A", 503)
            observe("down-two", second, "A", 502)
            observe("ok", first, "B", 200)
            assertEquals("single_channel", diagnosis()["scope"])
            observe("down-three", second, "B", 503)
            val broad = diagnosis()
            assertEquals("multiple_teams_and_channels", broad["scope"])
            assertEquals(2L, broad["affectedTeams"])
            assertEquals(2L, broad["affectedEndpoints"])
            assertEquals(1L, (broad["selected"] as ObservedTraffic).count5xx)
            assertEquals(3L, (broad["platform"] as ObservedTraffic).count5xx)
        }
    }

    @Test fun `an unpriced trial prevents a misleading gross margin while a known zero or a refusal does not`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'Trial')", team)
            val key = pg.apiKey(team)
            pg.db.update("INSERT INTO catalog_provider(id,name) VALUES ('actual','Provider A')")
            val from = Instant.now().truncatedTo(ChronoUnit.SECONDS)
            val ts = Timestamp.from(from)
            pg.db.update("""INSERT INTO billing_request(request_id,first_seen_at,accepted_at,sale_status,sale_currency,sale_amount)
                VALUES ('paid',?,?,'priced','CNY',10)""", ts, ts)
            pg.db.update("""INSERT INTO billing_request(request_id,first_seen_at,accepted_at,sale_status,sale_quote,
                    team_id,key_id,delivered_attempt_id,public_model)
                VALUES ('trial',?,?,'not_billable','{"reason":"site_trial"}',?,?,'c','private-model')""", ts, ts, team, key)
            pg.db.update("""INSERT INTO billing_attempt(request_id,attempt_id,started_at,usage_status,purchase_status,
                    purchase_currency,purchase_amount,purchase_quote)
                VALUES ('paid','a',?,'consistent','priced','CNY',0,'{"priceSource":"CARD"}'),
                       ('paid','b',?,'not_billable','priced','CNY',0,'{"priceSource":"DEFAULT_ZERO","reason":"rejected_before_execution"}')""", ts, ts)
            fun summary() = pg.db.operatingAmounts(from, from.plusSeconds(60)).single()
            val selection = CostSelection(window = HistoryWindow.require(from, from.plusSeconds(60)))
            fun report() = CostAnalyticsQuery(pg.reporting.named).overview("24h", null, null, "CNY", selection = selection)
            val priced = summary()
            assertEquals(0L, priced["defaultZeroAttempts"])
            assertEquals(0, BigDecimal.ONE.compareTo(priced["grossMarginRate"] as BigDecimal))
            val known = report()["summary"] as Map<*, *>
            assertEquals(0, (known["purchaseCost"] as BigDecimal).signum())
            assertEquals(10, (known["grossProfit"] as BigDecimal).intValueExact())
            pg.db.update("""INSERT INTO billing_attempt(request_id,attempt_id,started_at,usage_status,purchase_status,
                    purchase_currency,purchase_amount,purchase_quote,provider_id,start_fact,cache_hit,cache_miss,output_tokens)
                VALUES ('trial','c',?,'consistent','priced','CNY',0,'{"priceSource":"DEFAULT_ZERO"}',
                    'actual','{"model":"sample-chat"}',80,20,12)""", ts)
            val pending = summary()
            assertEquals(1L, pending["defaultZeroAttempts"])
            assertNull(pending["grossMarginRate"])
            val costs = report()
            val totals = costs["summary"] as Map<*, *>
            assertEquals(1L, totals["defaultZeroAttempts"])
            assertNull(totals["purchaseCost"])
            assertNull(totals["grossProfit"])
            assertNull(totals["grossMarginPct"])
            fun missingPrice(group: String) = (costs[group] as List<*>).map { it as Map<*, *> }
                .single { it["defaultZeroAttempts"] == 1L }
            for (group in listOf("dailyTrend", "byKey", "byTeam", "byUser", "byModelCost", "byProviderCost")) {
                assertNull(missingPrice(group)["cost"], group)
            }
            assertEquals(112, (missingPrice("byKey")["tokens"] as BigDecimal).intValueExact())
            assertEquals("sample-chat", missingPrice("byModelCost")["trialModel"])
            val supplier = missingPrice("byProviderCost")
            assertEquals("Provider A", supplier["providerName"])
            assertNull(supplier["sharePct"])
            assertNull(supplier["avgCostPer1k"])
        }
    }

    @Test fun `priced revenue costs and corrections stay separate for every attempt and currency`() {
        PostgresFixture.open().use { pg ->
            val start = Instant.now().truncatedTo(ChronoUnit.SECONDS)
            val ts = Timestamp.from(start)
            pg.db.update("""INSERT INTO billing_request(request_id,first_seen_at,accepted_at,sale_status,sale_currency,sale_amount)
                VALUES ('r',?,?,'priced','USD',10),('pending',?,?,'awaiting_usage',DEFAULT,DEFAULT)""",ts,ts,ts,ts)
            pg.db.update("""INSERT INTO billing_attempt(request_id,attempt_id,started_at,usage_status,purchase_status,purchase_currency,purchase_amount)
                VALUES ('r','a',?,'consistent','priced','CNY',2),('r','b',?,'consistent','priced','CNY',3)""",ts,ts)
            pg.db.update("""INSERT INTO billing_adjustment(id,request_id,attempt_id,currency,amount,reason,operator_id)
                VALUES (gen_random_uuid(),'r',DEFAULT,'USD',-1,'credit',?),(gen_random_uuid(),'r','a','CNY',1,'supplier adjustment',?)""",
                pg.financeActor, pg.financeActor)
            val totals = pg.db.operatingAmounts(start,start.plusSeconds(60)).associateBy { it["currency"] }
            assertEquals(BigDecimal("9"), totals.getValue("USD")["revenue"])
            assertNull(totals.getValue("USD")["cost"])
            assertEquals(BigDecimal("6"), totals.getValue("CNY")["cost"])
            assertNull(totals.getValue("CNY")["revenue"])
        }
    }
}
