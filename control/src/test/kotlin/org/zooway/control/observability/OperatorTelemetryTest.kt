package org.zooway.control.observability

import com.sun.net.httpserver.HttpServer
import org.zooway.common.observability.GatewayRequestId
import org.zooway.common.routing.ChannelRouting.Cause
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.alerts.*
import org.zooway.control.api.admin.observability.ExternalDashboardsController
import org.zooway.control.api.admin.observability.OperationsAlertsController
import org.zooway.control.api.admin.routing.ProviderConcurrencyAdminController
import org.zooway.control.asTestOperator
import org.zooway.control.billing.reports.CostAnalyticsQuery
import org.zooway.control.config.SystemConfigRepo
import org.zooway.control.observability.dashboard.ExternalDashboard
import org.zooway.control.observability.dashboard.ExternalDashboardSettingsService
import org.zooway.control.providerconcurrency.providerPools
import org.zooway.control.publishing.InboxManager
import org.zooway.control.publishing.InboxRepo
import org.zooway.control.routing.scope.ChannelCooldown
import java.net.InetSocketAddress
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.server.ResponseStatusException

internal class OperatorTelemetryTest {
    private val adminToken = UUID.randomUUID().toString()
    private val env = MockEnvironment().withProperty("control.accounts.admin-token",adminToken)
        .withProperty("control.accounts.service-token",UUID.randomUUID().toString())
    private fun scanner(pg: PostgresFixture, repo: AlertRepo, queries: AlertHistoryQuery) =
        AlertScanService(repo, queries, AlertSignalQuery(pg.db), CostAnalyticsQuery(NamedParameterJdbcTemplate(pg.db)),
            InboxManager(pg.tx, InboxRepo(pg.db), TeamRepo(pg.db)))

    private fun admin() = MockHttpServletRequest().asTestOperator().apply { addHeader("Authorization","Bearer $adminToken") }

    @Test
    fun `two dispatchers share an incident and an external response must confirm delivery`() {
        PostgresFixture.open().use { pg ->
            val repo = AlertRepo(pg.db)
            val queries = AlertHistoryQuery(pg.db)
            val client = AlertWebhookClient(pg.mapper, env)
            val channels = AlertManagementService(repo, queries, client)
            val auth = AccountFixture(pg.db, pg.tx).credentials(env)
            val scan = scanner(pg, repo, queries)
            val dispatch = AlertDeliveryService(repo, queries, client)
            val api = OperationsAlertsController(auth, dispatch, channels)
            val received = ConcurrentLinkedQueue<String>()
            val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
            server.createContext("/target") { http ->
                received.add(http.requestBody.readAllBytes().toString(Charsets.UTF_8))
                val reply = """{"code":19001}""".toByteArray()
                http.sendResponseHeaders(200,reply.size.toLong())
                http.responseBody.use { it.write(reply) }
            }
            server.start()
            try {
                val url = "http://127.0.0.1:${server.address.port}/target?secret=test-local-hook"
                val spec = AlertChannelInput("ops","ops","webhook",url)
                api.channel(admin(),spec)
                val mask = queries.list().single()["target"] as String
                assertFalse(mask.contains("test-local-hook"))
                channels.save(spec.copy(name="renamed",target=mask))
                api.update(admin(),"rule-netty",AlertRuleInput(true,listOf("ops")))
                pg.partitions().nodes(java.time.LocalDate.now())
                // The collector timestamps a sample before the alert scan. PG and the JVM can have different clocks.
                val sampledAt = java.sql.Timestamp.from(Instant.now().minusSeconds(2))
                pg.db.update("""INSERT INTO runtime_node_sample(boot_id,sampled_at,module,data) VALUES (?,?,'protocol',
                    '{"netty":{"allocator":{"pinnedDirectMb":80},"eventLoop":{"pendingTasks":0}}}'::jsonb)""", UUID.randomUUID(), sampledAt)
                scan.scan()
                scan.scan()
                Executors.newFixedThreadPool(2).use { executor ->
                    executor.invokeAll(List(2) { Callable(dispatch::drain) }).forEach { it.get() }
                }
                assertEquals(1,received.size)
                assertEquals("delivered",pg.db.queryForObject("SELECT status FROM alert_delivery",String::class.java))
                assertTrue(received.element().contains("eventId"))
                // The previous worker died after sending its third request but before saving the receipt.
                pg.db.update("UPDATE alert_delivery SET status='sending',attempts=3,next_attempt=now()-interval '1 second'")
                dispatch.drain()
                assertEquals(1,received.size)
                assertEquals("failed",pg.db.queryForObject("SELECT status FROM alert_delivery",String::class.java))
                channels.save(spec.copy(kind="feishu"))
                assertThrows(ResponseStatusException::class.java) { api.test(admin(),"ops") }
                assertTrue(received.last().contains("msg_type"))
                assertEquals("failed",pg.db.queryForObject("SELECT status FROM alert_delivery WHERE rule_id='test'",String::class.java))
            } finally { server.stop(0) }
        }
    }

    @Test
    fun `channel alerts are durable across fast recovery and deduplicated per isolation epoch`() {
        PostgresFixture.open().use { pg ->
            val channels = AlertManagementService(AlertRepo(pg.db), AlertHistoryQuery(pg.db), AlertWebhookClient(pg.mapper, env))
            channels.save(AlertChannelInput("oncall","On call","webhook","http://127.0.0.1/oncall"))
            val until = System.currentTimeMillis() + 1000
            fun change(epoch: Long, cause: Cause) = ChannelCooldown(cause,"credential:fixture",epoch,until,1)
            queueChannelAlerts(pg.db,listOf(change(0,Cause.CREDENTIAL)))
            pg.db.update("UPDATE alert_rule SET enabled=true,channel_ids=ARRAY['oncall'] WHERE id='rule-provider-credential'")
            val batch = listOf(change(1,Cause.CREDENTIAL),change(1,Cause.CREDENTIAL),change(1,Cause.CONTENT),
                change(1,Cause.BILLING),change(2,Cause.CREDENTIAL))
            repeat(2) { queueChannelAlerts(pg.db,batch) }
            assertEquals(listOf("rule-provider-credential/credential:fixture/1", "rule-provider-credential/credential:fixture/2"),
                pg.db.queryForList("SELECT event_key FROM alert_delivery ORDER BY event_key",String::class.java))
        }
    }

    @Test
    fun `server errors and overdue uploads produce alerts for the affected interval and sender`() {
        PostgresFixture.open().use { pg ->
            val queries = AlertHistoryQuery(pg.db)
            val signals = scanner(pg, AlertRepo(pg.db), queries)
            val history = pg.requestHistory()
            val now = Instant.now().minusSeconds(1)
            fun terminal(status: Int, at: Instant) = pg.mapper.createObjectNode()
                .put("event","gateway_request_finished").put("service","gateway").put("api","chat/completions")
                .put("requestId",GatewayRequestId.create(at)).put("attemptId",UUID.randomUUID().toString())
                .put("httpStatus",status).put("endpointId","station-a").put("timestamp",at.toString())
            // Reduced trace mode sends only terminal summaries, including successful calls in the denominator.
            history.store(listOf(terminal(502,now),terminal(200,now),terminal(503,now.minusSeconds(3600))))
            pg.db.update("""INSERT INTO report_source(role,instance,stream,segment,observed_offset,confirmed_offset,pending_since)
                VALUES ('protocol','one','billing',repeat('a',64),110,10,now()-interval '10 minutes'),
                ('protocol','two','billing',repeat('b',64),110,10,now())""")
            val hits = queries.rules().associate { it.id to signals.find(it,Instant.now()) }
            val errors = hits.getValue("rule-5xx")
            assertEquals(setOf("all","station-a"),errors.map { it.subject }.toSet())
            assertTrue(errors.all { it.description.contains("50.00%") })
            assertEquals("protocol/one",hits.getValue("rule-report").single().subject)
            assertTrue(hits.getValue("rule-report").single().description.contains("100 字节"))
            assertTrue(hits.filterKeys { it !in setOf("rule-5xx","rule-report") }.values.all { it.isEmpty() })
        }
    }

    @Test
    fun `displayed allocations and measured concurrency are distinct and stale pods drop out`() {
        PostgresFixture.open().use { pg ->
            val api = ProviderConcurrencyAdminController(AccountFixture(pg.db, pg.tx).credentials(env), pg.providerPools())
            val now = System.currentTimeMillis()
            val round = now / 60000
            pg.db.update("""INSERT INTO provider_concurrency(provider_concurrency_key,total,base_percent,grant_percent,allocation_round,base_budget)
                VALUES ('fixture',100,80,5,?,80)""",round)
            assertEquals(-1L,api.list(admin()).getValue("fixture").liveUsage!!["inFlight"])
            pg.db.update("""INSERT INTO provider_concurrency_pod(pod_id,seen_round,sampled_at,in_flight) VALUES ('one',?,now(),'{"fixture":3}'),
                ('two',?,now(),'{"fixture":2}'),('stale',?,now(),'{"fixture":100}')""",round,round,round-3)
            pg.partitions().providerGrants(Instant.now())
            pg.db.update("""INSERT INTO provider_concurrency_grant(request_id,provider_concurrency_key,pod_id,allocation_round,granted,remaining,
                granted_at_ms,expires_at_ms) VALUES (?,'fixture','one',?,5,4,?,?)""",UUID.randomUUID(),round,now,now+305000)
            val live = api.list(admin()).getValue("fixture").liveUsage!!
            assertEquals(5L,live["inFlight"])
            assertEquals(80,live["baseAllocated"])
            assertEquals(4L,live["mobileGranted"])
            assertEquals(listOf("one","two"),live["podIds"])
            pg.db.update("UPDATE provider_concurrency_pod SET in_flight='{}', sampled_at='epoch' WHERE pod_id='one'")
            assertEquals(-1L,api.list(admin()).getValue("fixture").liveUsage!!["inFlight"])
            pg.db.update("UPDATE provider_concurrency_pod SET in_flight='{}',sampled_at=clock_timestamp()")
            assertEquals(0L,api.list(admin()).getValue("fixture").liveUsage!!["inFlight"])
            val dashboards = ExternalDashboardsController(AccountFixture(pg.db, pg.tx).credentials(env), ExternalDashboardSettingsService(SystemConfigRepo(pg.db)))
            dashboards.replace(admin(),listOf(ExternalDashboard("graf","Operations","grafana","https://charts.example/d/test",true)))
            assertTrue(dashboards.list(admin())[0]["embed"].asBoolean())
            assertThrows(ResponseStatusException::class.java) { dashboards.replace(admin(), listOf(ExternalDashboard("x","x","other","file:///tmp/x"))) }
            assertEquals(1,dashboards.list(admin()).size())
        }
    }
}
